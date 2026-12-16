package com.ks.utility.file.doc

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileType
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Streaming RFC-4180 CSV parser supporting quoted fields, escaped `""` quotes, multiline cells,
 * `\r\n`/`\n`/`\r` record endings, and strict byte/row/column/cell safety limits.
 */
internal object CsvParser {
    private enum class State {
        FIELD_START,
        UNQUOTED,
        QUOTED,
        QUOTE_IN_QUOTED,
    }

    fun parse(
        input: InputStream,
        sheetName: String = "CSV",
        delimiter: Char = ',',
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<TableDocument> {
        val counted = CountingInputStream(BufferedInputStream(input.cancellable(options)), options.maxBytes)
        return try {
            val allRows = mutableListOf<List<String>>()
            var truncated = false
            InputStreamReader(counted, options.charset).use { reader ->
                var state = State.FIELD_START
                val field = StringBuilder()
                val currentRow = mutableListOf<String>()
                var firstChar = true
                var chInt = reader.read()

                fun appendFieldChar(c: Char) {
                    if (field.length >= options.maxCellChars) {
                        throw CellLimitException("CSV cell exceeds maxCellChars (${options.maxCellChars})")
                    }
                    field.append(c)
                }

                fun finishField() {
                    if (currentRow.size < options.maxColumns) {
                        currentRow += field.toString()
                    } else {
                        truncated = true
                    }
                    field.setLength(0)
                }

                fun finishRow() {
                    if (allRows.size >= options.maxRows) {
                        truncated = true
                        currentRow.clear()
                        return
                    }
                    allRows += currentRow.toList()
                    currentRow.clear()
                }

                while (chInt >= 0) {
                    val ch = chInt.toChar()
                    if (firstChar) {
                        firstChar = false
                        if (ch == '\uFEFF') {
                            chInt = reader.read()
                            continue
                        }
                    }

                    when (state) {
                        State.FIELD_START -> when (ch) {
                            '"' -> state = State.QUOTED
                            delimiter -> {
                                finishField()
                                state = State.FIELD_START
                            }
                            '\r' -> {
                                finishField()
                                finishRow()
                                val next = reader.read()
                                if (next >= 0 && next.toChar() != '\n') {
                                    chInt = next
                                    state = State.FIELD_START
                                    continue
                                }
                                state = State.FIELD_START
                            }
                            '\n' -> {
                                finishField()
                                finishRow()
                                state = State.FIELD_START
                            }
                            else -> {
                                appendFieldChar(ch)
                                state = State.UNQUOTED
                            }
                        }

                        State.UNQUOTED -> when (ch) {
                            delimiter -> {
                                finishField()
                                state = State.FIELD_START
                            }
                            '\r' -> {
                                finishField()
                                finishRow()
                                val next = reader.read()
                                if (next >= 0 && next.toChar() != '\n') {
                                    chInt = next
                                    state = State.FIELD_START
                                    continue
                                }
                                state = State.FIELD_START
                            }
                            '\n' -> {
                                finishField()
                                finishRow()
                                state = State.FIELD_START
                            }
                            '"' -> return DocumentResult.Failure(
                                FileEngineError.MalformedDocument("Unexpected quote in unquoted CSV field", FileType.CSV),
                            )
                            else -> appendFieldChar(ch)
                        }

                        State.QUOTED -> when (ch) {
                            '"' -> state = State.QUOTE_IN_QUOTED
                            else -> appendFieldChar(ch)
                        }

                        State.QUOTE_IN_QUOTED -> when (ch) {
                            '"' -> {
                                appendFieldChar('"')
                                state = State.QUOTED
                            }
                            delimiter -> {
                                finishField()
                                state = State.FIELD_START
                            }
                            '\r' -> {
                                finishField()
                                finishRow()
                                val next = reader.read()
                                if (next >= 0 && next.toChar() != '\n') {
                                    chInt = next
                                    state = State.FIELD_START
                                    continue
                                }
                                state = State.FIELD_START
                            }
                            '\n' -> {
                                finishField()
                                finishRow()
                                state = State.FIELD_START
                            }
                            else -> return DocumentResult.Failure(
                                FileEngineError.MalformedDocument("Unexpected character '$ch' after closing CSV quote", FileType.CSV),
                            )
                        }
                    }

                    if (truncated && allRows.size >= options.maxRows) {
                        break
                    }
                    chInt = reader.read()
                }

                if (state == State.QUOTED) {
                    return DocumentResult.Failure(
                        FileEngineError.MalformedDocument("Unterminated quoted CSV field at end of input", FileType.CSV),
                    )
                }

                if (state == State.UNQUOTED || state == State.QUOTE_IN_QUOTED || currentRow.isNotEmpty() || field.isNotEmpty()) {
                    finishField()
                    finishRow()
                }
            }

            val headers = allRows.firstOrNull().orEmpty()
            val dataRows = if (allRows.size > 1) allRows.drop(1) else emptyList()
            val sheet = SheetTable(
                name = sheetName,
                headers = headers,
                rows = dataRows,
                truncated = truncated,
            )
            DocumentResult.Success(TableDocument(type = FileType.CSV, title = sheetName, sheets = listOf(sheet)))
        } catch (e: DocumentCancelledException) {
            DocumentResult.Failure(FileEngineError.Cancelled)
        } catch (e: SizeLimitException) {
            DocumentResult.Failure(FileEngineError.SizeLimitExceeded(e.actualBytes, e.limitBytes))
        } catch (e: CellLimitException) {
            DocumentResult.Failure(FileEngineError.MalformedDocument(e.message ?: "CSV cell limit exceeded", FileType.CSV))
        } catch (e: Exception) {
            DocumentResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Malformed CSV input", FileType.CSV))
        }
    }

    private class CellLimitException(message: String) : RuntimeException(message)

    private class CountingInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var count = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                count++
                if (count > maxBytes) throw SizeLimitException(count, maxBytes)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                count += n
                if (count > maxBytes) throw SizeLimitException(count, maxBytes)
            }
            return n
        }

        override fun close() = delegate.close()
    }
}
