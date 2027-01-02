// A plugin that two projects use is loaded once, here, so that they share its build service.
plugins {
    alias(libs.plugins.spotless) apply false
    alias(libs.plugins.pitest) apply false
}
