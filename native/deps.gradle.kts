
dependencies {
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-transformer:1.5.1")
}

dependencies { implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0") }
android { buildTypes { getByName("release") { isMinifyEnabled = false; isShrinkResources = false } } }
