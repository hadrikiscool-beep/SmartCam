plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // Same Java API on both platforms: the app supplies onnxruntime-android at
    // runtime, while desktop tests run the shipped models with this artifact.
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.25.1")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.25.1")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    systemProperty("models", rootProject.file("app/src/main/assets").path)
    // Optional folder of photos for the closed-loop simulation on real scenes.
    providers.gradleProperty("scenes").orNull?.let { systemProperty("scenes", it) }
    providers.gradleProperty("shots").orNull?.let { systemProperty("shots", it) }
    // A photo to put through every film; results go to the folder given by -Pshots.
    providers.gradleProperty("photo").orNull?.let { systemProperty("photo", it) }
    testLogging { showStandardStreams = true }
}
