// Adds `resolveDeviceTestDependencies` to :app. It downloads the artifacts that
// `connectedDebugAndroidTest` resolves only when it starts device tests (the unified test
// platform and orchestrator APKs), so CI can fetch them once in the build job and run the
// emulator shards with `--offline`.
gradle.rootProject {
    project(":app") {
        tasks.register("resolveDeviceTestDependencies") {
            val deviceTestDeps = configurations.matching {
                it.isCanBeResolved &&
                    (it.name == "androidTestUtil" || it.name.startsWith("unified-test-platform-"))
            }
            doLast {
                deviceTestDeps.forEach { config ->
                    logger.lifecycle("${config.name}: ${config.resolve().size} files")
                }
            }
        }
    }
}
