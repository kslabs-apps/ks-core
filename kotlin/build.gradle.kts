// The plugins of every module, so one Kotlin version applies to them all. The modules are the
// helpers (specs/plan-modules.md); the root holds no code.
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}
