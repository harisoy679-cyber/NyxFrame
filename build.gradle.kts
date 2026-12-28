plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "1.9.20" apply false
}
tasks.register("clean", Delete::class) {
    delete(rootProject.buildDir)
}