// surefold over the JDK's own structured concurrency. StructuredTaskScope is a preview API in 27
// (JEP 533) and proposed final in 28 unchanged (JEP 543), so this module compiles against 27 and is
// built and tested, but not published (see `unpublished` in the root build).
dependencies {
    api(project(":surefold"))
    testImplementation(project(":surefold-assert"))
}

// Compiles against 27's class library, for bytecode 26. From Kotlin 2.5 the toolchain alone would target 27,
// which detekt's compiler does not accept yet. The Java task has no sources and only has to agree with it for
// Gradle's target check.
kotlin {
    jvmToolchain(27)
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_26) }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(26)
}

tasks.test {
    // Kotlin marks no class file as preview and the JDK checks none of these calls at runtime, so the
    // tests run without --enable-preview: what a consumer on 27 would get.
    val mainRuntime = configurations.runtimeClasspath
    inputs.files(mainRuntime).withPropertyName("mainRuntimeClasspath")
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dsurefold.structured.runtimeClasspath=" +
                    mainRuntime.get().joinToString(File.pathSeparator) { it.name },
            )
        },
    )
}
