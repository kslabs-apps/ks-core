#include <jni.h>

#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#if !defined(_WIN32)
#include <clocale>
#endif

// UnRAR library headers (compiled with -DRARDLL -DSILENT).
#include "rar.hpp"

namespace {

constexpr size_t kTransferBufferSize = 64 * 1024;
constexpr uint64_t kWindowsEpochOffsetMs = 11644473600000ULL;

// UnRAR keeps process-global ErrHandler state; serialize native calls so
// concurrent JVM coroutines never corrupt each other's error status.
std::mutex g_unrarMutex;

void secureZeroWString(std::wstring &s) {
    if (s.empty()) return;
    volatile wchar_t *p = &s[0];
    for (size_t i = 0; i < s.size(); ++i) {
        p[i] = 0;
    }
    s.clear();
}

std::wstring jcharsToWString(const jchar *chars, jsize len) {
    std::wstring out;
    if (chars == nullptr || len <= 0) return out;
    out.reserve(static_cast<size_t>(len));
    if constexpr (sizeof(wchar_t) == 2) {
        for (jsize i = 0; i < len; ++i) {
            out.push_back(static_cast<wchar_t>(chars[i]));
        }
    } else {
        // UTF-16 -> UTF-32 (macOS & Linux where sizeof(wchar_t) == 4)
        for (jsize i = 0; i < len; ++i) {
            uint32_t c = static_cast<uint32_t>(chars[i]);
            if (c >= 0xD800U && c <= 0xDBFFU && (i + 1) < len) {
                uint32_t low = static_cast<uint32_t>(chars[i + 1]);
                if (low >= 0xDC00U && low <= 0xDFFFU) {
                    uint32_t cp = 0x10000U + (((c - 0xD800U) << 10) | (low - 0xDC00U));
                    out.push_back(static_cast<wchar_t>(cp));
                    ++i;
                    continue;
                }
            }
            out.push_back(static_cast<wchar_t>(c));
        }
    }
    return out;
}

std::wstring jstringToWString(JNIEnv *env, jstring str) {
    if (str == nullptr) return {};
    jsize len = env->GetStringLength(str);
    if (len <= 0) return {};
    const jchar *chars = env->GetStringChars(str, nullptr);
    if (chars == nullptr) return {};
    std::wstring result = jcharsToWString(chars, len);
    env->ReleaseStringChars(str, chars);
    return result;
}

jstring wstringToJString(JNIEnv *env, const wchar_t *ws) {
    if (ws == nullptr) return nullptr;
    size_t len = std::wcslen(ws);
    if (len == 0) {
        return env->NewString(nullptr, 0);
    }
    if constexpr (sizeof(wchar_t) == 2) {
        return env->NewString(reinterpret_cast<const jchar *>(ws), static_cast<jsize>(len));
    } else {
        std::vector<jchar> utf16;
        utf16.reserve(len);
        for (size_t i = 0; i < len; ++i) {
            uint32_t cp = static_cast<uint32_t>(ws[i]);
            if (cp <= 0xFFFFU) {
                utf16.push_back(static_cast<jchar>(cp));
            } else if (cp <= 0x10FFFFU) {
                cp -= 0x10000U;
                utf16.push_back(static_cast<jchar>(0xD800U | (cp >> 10)));
                utf16.push_back(static_cast<jchar>(0xDC00U | (cp & 0x3FFU)));
            } else {
                utf16.push_back(static_cast<jchar>(0xFFFD));
            }
        }
        return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
    }
}

void ensureUnixUtf8Locale() {
#if defined(_UNIX) && !defined(_APPLE)
    static std::once_flag once;
    std::call_once(once, []() {
        const char *cur = std::setlocale(LC_CTYPE, nullptr);
        if (cur == nullptr || std::strcmp(cur, "C") == 0 || std::strcmp(cur, "POSIX") == 0) {
            if (std::setlocale(LC_CTYPE, "C.UTF-8") == nullptr) {
                std::setlocale(LC_CTYPE, "");
            }
        }
    });
#endif
}

struct NativeRarHandle {
    HANDLE hArc = nullptr;
    std::wstring password;
    bool hasPassword = false;
    int passwordProvidedCount = 0;
    bool passwordMissing = false;
    bool passwordWrong = false;
    bool abortedBySink = false;

    std::vector<std::wstring> volumes;
    size_t nextVolumeIndex = 1;

    // Active only during nativeProcessFile on the calling thread.
    JNIEnv *currentEnv = nullptr;
    jobject currentSink = nullptr;
    jmethodID onDataMid = nullptr;
    jbyteArray transferBuf = nullptr;

    ~NativeRarHandle() {
        secureZeroWString(password);
    }
};

int CALLBACK UnrarCallback(UINT msg, LPARAM userData, LPARAM p1, LPARAM p2) {
    auto *ctx = reinterpret_cast<NativeRarHandle *>(userData);
    if (ctx == nullptr) return -1;

    switch (msg) {
        case UCM_PROCESSDATA: {
            if (ctx->currentEnv == nullptr || ctx->currentSink == nullptr || ctx->onDataMid == nullptr) {
                // No sink attached (e.g., listing or skipping); continue.
                return 1;
            }
            const auto *data = reinterpret_cast<const uint8_t *>(p1);
            size_t remaining = static_cast<size_t>(p2);
            size_t offset = 0;
            while (remaining > 0) {
                jsize chunkLen = static_cast<jsize>(remaining > kTransferBufferSize ? kTransferBufferSize : remaining);
                ctx->currentEnv->SetByteArrayRegion(
                    ctx->transferBuf,
                    0,
                    chunkLen,
                    reinterpret_cast<const jbyte *>(data + offset)
                );
                if (ctx->currentEnv->ExceptionCheck()) {
                    ctx->abortedBySink = true;
                    return -1;
                }
                jboolean keepGoing = ctx->currentEnv->CallBooleanMethod(
                    ctx->currentSink,
                    ctx->onDataMid,
                    ctx->transferBuf,
                    chunkLen
                );
                if (ctx->currentEnv->ExceptionCheck() || keepGoing == JNI_FALSE) {
                    ctx->abortedBySink = true;
                    return -1;
                }
                offset += static_cast<size_t>(chunkLen);
                remaining -= static_cast<size_t>(chunkLen);
            }
            return 1;
        }

        case UCM_NEEDPASSWORDW: {
            auto *buf = reinterpret_cast<wchar_t *>(p1);
            size_t cap = static_cast<size_t>(p2);
            if (buf == nullptr || cap == 0) return -1;
            buf[0] = 0;

            if (!ctx->hasPassword || ctx->password.empty()) {
                ctx->passwordMissing = true;
                return -1;
            }
            if (ctx->passwordProvidedCount > 0) {
                // UnRAR asked a second time -> supplied password did not decrypt.
                ctx->passwordWrong = true;
                return -1;
            }
            size_t copyLen = ctx->password.size();
            if (copyLen >= cap) copyLen = cap - 1;
            std::memcpy(buf, ctx->password.data(), copyLen * sizeof(wchar_t));
            buf[copyLen] = 0;
            ctx->passwordProvidedCount++;
            return 1;
        }

        case UCM_NEEDPASSWORD: {
            // Always prefer UCM_NEEDPASSWORDW; if UnRAR fell back to ANSI it means
            // we returned -1 or empty in W, so abort cleanly rather than prompting twice.
            return -1;
        }

        case UCM_CHANGEVOLUMEW: {
            if (p2 == RAR_VOL_NOTIFY) {
                const auto *notified = reinterpret_cast<const wchar_t *>(p1);
                if (notified != nullptr && ctx->nextVolumeIndex < ctx->volumes.size()) {
                    if (ctx->volumes[ctx->nextVolumeIndex] == notified) {
                        ctx->nextVolumeIndex++;
                    }
                }
                return 1;
            }
            if (p2 == RAR_VOL_ASK) {
                auto *nameBuf = reinterpret_cast<wchar_t *>(p1);
                if (nameBuf != nullptr && ctx->nextVolumeIndex < ctx->volumes.size()) {
                    const std::wstring &nextPath = ctx->volumes[ctx->nextVolumeIndex++];
                    size_t maxChars = MAXPATHSIZE - 1;
                    size_t copyLen = nextPath.size() > maxChars ? maxChars : nextPath.size();
                    std::memcpy(nameBuf, nextPath.data(), copyLen * sizeof(wchar_t));
                    nameBuf[copyLen] = 0;
                    return 1;
                }
                // Missing volume: returning -1 avoids UnRAR's infinite ask loop.
                return -1;
            }
            return -1;
        }

        case UCM_CHANGEVOLUME: {
            return (p2 == RAR_VOL_NOTIFY) ? 1 : -1;
        }

        case UCM_LARGEDICT: {
            // Security guard against multi-gigabyte dictionary OOM bombs.
            return -1;
        }

        default:
            return 1;
    }
}

int64_t winFileTimeToEpochMs(uint32_t low, uint32_t high) {
    uint64_t ft = (static_cast<uint64_t>(high) << 32) | static_cast<uint64_t>(low);
    if (ft == 0) return INT64_MIN;
    uint64_t ms = ft / 10000ULL;
    if (ms < kWindowsEpochOffsetMs) return INT64_MIN;
    return static_cast<int64_t>(ms - kWindowsEpochOffsetMs);
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_ks_utility_archive_unrar_UnrarNative_nativeGetDllVersion(JNIEnv *, jclass) {
    return static_cast<jint>(RARGetDllVersion());
}

JNIEXPORT void JNICALL
Java_com_ks_utility_archive_unrar_UnrarNative_nativeOpen(
    JNIEnv *env,
    jclass,
    jstring jPath,
    jint openMode,
    jcharArray jPassword,
    jobjectArray jVolumes,
    jobject outOutcome
) {
    ensureUnixUtf8Locale();

    std::wstring widePath = jstringToWString(env, jPath);
    auto *ctx = new NativeRarHandle();

    if (jPassword != nullptr) {
        jsize pwLen = env->GetArrayLength(jPassword);
        if (pwLen > 0) {
            jchar *pwChars = env->GetCharArrayElements(jPassword, nullptr);
            if (pwChars != nullptr) {
                ctx->password = jcharsToWString(pwChars, pwLen);
                ctx->hasPassword = true;
                env->ReleaseCharArrayElements(jPassword, pwChars, JNI_ABORT);
            }
        }
    }

    if (jVolumes != nullptr) {
        jsize count = env->GetArrayLength(jVolumes);
        ctx->volumes.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; ++i) {
            auto elem = static_cast<jstring>(env->GetObjectArrayElement(jVolumes, i));
            ctx->volumes.push_back(jstringToWString(env, elem));
            if (elem != nullptr) env->DeleteLocalRef(elem);
        }
    }

    RAROpenArchiveDataEx openData{};
    std::vector<wchar_t> pathBuf(widePath.begin(), widePath.end());
    pathBuf.push_back(0);
    openData.ArcNameW = pathBuf.data();
    openData.OpenMode = static_cast<unsigned int>(openMode);
    openData.Callback = UnrarCallback;
    openData.UserData = reinterpret_cast<LPARAM>(ctx);

    HANDLE hArc = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_unrarMutex);
        ErrHandler.Clean();
        hArc = RAROpenArchiveEx(&openData);
    }

    jclass outcomeCls = env->GetObjectClass(outOutcome);
    jfieldID fHandle = env->GetFieldID(outcomeCls, "handle", "J");
    jfieldID fOpenResult = env->GetFieldID(outcomeCls, "openResult", "I");
    jfieldID fArchiveFlags = env->GetFieldID(outcomeCls, "archiveFlags", "I");
    jfieldID fPwMissing = env->GetFieldID(outcomeCls, "passwordMissing", "Z");
    jfieldID fPwWrong = env->GetFieldID(outcomeCls, "passwordWrong", "Z");

    env->SetIntField(outOutcome, fOpenResult, static_cast<jint>(openData.OpenResult));
    env->SetIntField(outOutcome, fArchiveFlags, static_cast<jint>(openData.Flags));
    env->SetBooleanField(outOutcome, fPwMissing, ctx->passwordMissing ? JNI_TRUE : JNI_FALSE);
    env->SetBooleanField(outOutcome, fPwWrong, ctx->passwordWrong ? JNI_TRUE : JNI_FALSE);

    if (hArc != nullptr && openData.OpenResult == ERAR_SUCCESS) {
        ctx->hArc = hArc;
        env->SetLongField(outOutcome, fHandle, static_cast<jlong>(reinterpret_cast<intptr_t>(ctx)));
    } else {
        if (hArc != nullptr) {
            std::lock_guard<std::mutex> lock(g_unrarMutex);
            ErrHandler.Clean();
            RARCloseArchive(hArc);
        }
        delete ctx;
        env->SetLongField(outOutcome, fHandle, 0L);
    }
    env->DeleteLocalRef(outcomeCls);
}

JNIEXPORT jint JNICALL
Java_com_ks_utility_archive_unrar_UnrarNative_nativeReadHeader(
    JNIEnv *env,
    jclass,
    jlong handleVal,
    jobject outHeader
) {
    auto *ctx = reinterpret_cast<NativeRarHandle *>(static_cast<intptr_t>(handleVal));
    if (ctx == nullptr || ctx->hArc == nullptr) {
        return ERAR_EOPEN;
    }

    RARHeaderDataEx hdr{};
    std::vector<wchar_t> fileNameEx(8192, 0);
    std::vector<wchar_t> redirName(4096, 0);
    hdr.FileNameEx = fileNameEx.data();
    hdr.FileNameExSize = static_cast<unsigned int>(fileNameEx.size());
    hdr.RedirName = redirName.data();
    hdr.RedirNameSize = static_cast<unsigned int>(redirName.size());

    int code = 0;
    {
        std::lock_guard<std::mutex> lock(g_unrarMutex);
        ErrHandler.Clean();
        ctx->passwordMissing = false;
        ctx->passwordWrong = false;
        ctx->abortedBySink = false;
        code = RARReadHeaderEx(ctx->hArc, &hdr);
    }

    jclass hdrCls = env->GetObjectClass(outHeader);
    jfieldID fPwMissing = env->GetFieldID(hdrCls, "passwordMissing", "Z");
    jfieldID fPwWrong = env->GetFieldID(hdrCls, "passwordWrong", "Z");
    env->SetBooleanField(outHeader, fPwMissing, ctx->passwordMissing ? JNI_TRUE : JNI_FALSE);
    env->SetBooleanField(outHeader, fPwWrong, ctx->passwordWrong ? JNI_TRUE : JNI_FALSE);

    if (code == ERAR_SUCCESS) {
        const wchar_t *namePtr = (fileNameEx[0] != 0) ? fileNameEx.data() : hdr.FileNameW;
        jstring jName = wstringToJString(env, namePtr);

        uint64_t packSize = (static_cast<uint64_t>(hdr.PackSizeHigh) << 32) | static_cast<uint64_t>(hdr.PackSize);
        uint64_t unpSize = (static_cast<uint64_t>(hdr.UnpSizeHigh) << 32) | static_cast<uint64_t>(hdr.UnpSize);
        int64_t unpSigned = (unpSize == UINT64_MAX) ? -1LL : static_cast<int64_t>(unpSize);
        int64_t packSigned = (packSize == UINT64_MAX) ? -1LL : static_cast<int64_t>(packSize);
        int64_t mtimeMs = winFileTimeToEpochMs(hdr.MtimeLow, hdr.MtimeHigh);

        jstring jRedir = nullptr;
        if (hdr.RedirType != 0 && redirName[0] != 0) {
            jRedir = wstringToJString(env, redirName.data());
        }

        env->SetObjectField(outHeader, env->GetFieldID(hdrCls, "fileName", "Ljava/lang/String;"), jName);
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "flags", "I"), static_cast<jint>(hdr.Flags));
        env->SetLongField(outHeader, env->GetFieldID(hdrCls, "packSize", "J"), static_cast<jlong>(packSigned));
        env->SetLongField(outHeader, env->GetFieldID(hdrCls, "unpSize", "J"), static_cast<jlong>(unpSigned));
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "hostOs", "I"), static_cast<jint>(hdr.HostOS));
        env->SetLongField(outHeader, env->GetFieldID(hdrCls, "fileCrc", "J"), static_cast<jlong>(static_cast<uint32_t>(hdr.FileCRC)));
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "hashType", "I"), static_cast<jint>(hdr.HashType));
        env->SetLongField(outHeader, env->GetFieldID(hdrCls, "mtimeEpochMs", "J"), static_cast<jlong>(mtimeMs));
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "unpVer", "I"), static_cast<jint>(hdr.UnpVer));
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "method", "I"), static_cast<jint>(hdr.Method));
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "fileAttr", "I"), static_cast<jint>(hdr.FileAttr));
        env->SetIntField(outHeader, env->GetFieldID(hdrCls, "redirType", "I"), static_cast<jint>(hdr.RedirType));
        env->SetObjectField(outHeader, env->GetFieldID(hdrCls, "redirName", "Ljava/lang/String;"), jRedir);

        if (jName != nullptr) env->DeleteLocalRef(jName);
        if (jRedir != nullptr) env->DeleteLocalRef(jRedir);
    }

    env->DeleteLocalRef(hdrCls);
    return static_cast<jint>(code);
}

JNIEXPORT jint JNICALL
Java_com_ks_utility_archive_unrar_UnrarNative_nativeProcessFile(
    JNIEnv *env,
    jclass,
    jlong handleVal,
    jint operation,
    jobject sink,
    jintArray outStatus
) {
    auto *ctx = reinterpret_cast<NativeRarHandle *>(static_cast<intptr_t>(handleVal));
    if (ctx == nullptr || ctx->hArc == nullptr) {
        return ERAR_EOPEN;
    }

    // Security invariant: C++ NEVER writes extracted files directly to disk.
    // Only RAR_SKIP (0) and RAR_TEST (1, streaming via UCM_PROCESSDATA) are permitted.
    if (operation != RAR_SKIP && operation != RAR_TEST) {
        return ERAR_UNKNOWN;
    }

    jbyteArray transferBuf = nullptr;
    jmethodID onDataMid = nullptr;
    if (sink != nullptr && operation == RAR_TEST) {
        jclass sinkCls = env->GetObjectClass(sink);
        onDataMid = env->GetMethodID(sinkCls, "onData", "([BI)Z");
        env->DeleteLocalRef(sinkCls);
        if (onDataMid == nullptr) {
            return ERAR_UNKNOWN;
        }
        transferBuf = env->NewByteArray(static_cast<jsize>(kTransferBufferSize));
        if (transferBuf == nullptr) {
            return ERAR_NO_MEMORY;
        }
    }

    int code = 0;
    {
        std::lock_guard<std::mutex> lock(g_unrarMutex);
        ErrHandler.Clean();
        ctx->passwordMissing = false;
        ctx->passwordWrong = false;
        ctx->abortedBySink = false;
        ctx->currentEnv = env;
        ctx->currentSink = sink;
        ctx->onDataMid = onDataMid;
        ctx->transferBuf = transferBuf;

        code = RARProcessFileW(ctx->hArc, static_cast<int>(operation), nullptr, nullptr);

        ctx->currentEnv = nullptr;
        ctx->currentSink = nullptr;
        ctx->onDataMid = nullptr;
        ctx->transferBuf = nullptr;
    }

    if (transferBuf != nullptr) {
        env->DeleteLocalRef(transferBuf);
    }

    if (outStatus != nullptr && env->GetArrayLength(outStatus) >= 3) {
        jint status[3] = {
            ctx->passwordMissing ? 1 : 0,
            ctx->passwordWrong ? 1 : 0,
            ctx->abortedBySink ? 1 : 0,
        };
        env->SetIntArrayRegion(outStatus, 0, 3, status);
    }

    return static_cast<jint>(code);
}

JNIEXPORT jint JNICALL
Java_com_ks_utility_archive_unrar_UnrarNative_nativeClose(
    JNIEnv *,
    jclass,
    jlong handleVal
) {
    auto *ctx = reinterpret_cast<NativeRarHandle *>(static_cast<intptr_t>(handleVal));
    if (ctx == nullptr) return ERAR_SUCCESS;

    int code = ERAR_SUCCESS;
    if (ctx->hArc != nullptr) {
        std::lock_guard<std::mutex> lock(g_unrarMutex);
        ErrHandler.Clean();
        code = RARCloseArchive(ctx->hArc);
        ctx->hArc = nullptr;
    }
    delete ctx;
    return static_cast<jint>(code);
}

}  // extern "C"
