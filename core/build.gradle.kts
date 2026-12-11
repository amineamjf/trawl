// :core, the engine of Amin AI Search as a Kotlin Multiplatform library (android + jvm targets), adapted from Trawl's build
// (Apache License 2.0). All code lives in jvmCommonMain: plain Kotlin on the JDK, compiled once per target, so its tests run on the JVM.
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins {
  alias(libs.plugins.kotlin.multiplatform)
  alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
  android {
    namespace = "ma.amin.aisearch.core"
    compileSdk = 37
    minSdk = 26
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    withHostTest {
      isReturnDefaultValues = true
    }
  }
  jvm {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }

  @OptIn(ExperimentalKotlinGradlePluginApi::class)
  applyDefaultHierarchyTemplate {
    common {
      group("jvmCommon") {
        // withAndroidTarget() does not match AGP's Kotlin-multiplatform android target, so name its compilations by hand.
        withCompilations { it.target.name == "android" }
        withJvm()
      }
    }
  }

  sourceSets {
    commonMain.dependencies {
      api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
      api(libs.androidx.sqlite.bundled)   // the index and the vector store speak androidx.sqlite (Db, IndexStore)
    }
    named("jvmCommonMain") {
      dependencies {
        // android.jar carries org.json on a phone; the jvm target brings the real library (jvmMain below).
        compileOnly("org.json:json:20251224")
        // ... and org.xmlpull.v1 (the pull-parser API), which android.jar also carries; jvmMain brings the kxml2 implementation.
        compileOnly("net.sf.kxml:kxml2:2.3.0")
      }
    }
    jvmMain.dependencies {
      implementation("org.json:json:20251224")
      implementation("net.sf.kxml:kxml2:2.3.0")
    }
    // Tests in jvmCommonTest run twice, once per target (jvmTest and the Android host test), like the code they cover.
    named("jvmCommonTest") {
      dependencies {
        implementation(libs.junit)
      }
    }
    jvmTest.dependencies {
      implementation("org.json:json:20251224")
      implementation(libs.androidx.sqlite.bundled.jvm)
    }
    getByName("androidHostTest").dependencies {
      // android.jar's org.json is a stub on the JVM; the tests read and write the real one (as :app's unit tests do).
      implementation("org.json:json:20180813")
      implementation("net.sf.kxml:kxml2:2.3.0")
      implementation(libs.androidx.sqlite.bundled.jvm)
    }
  }
}

// The JVM SQLite driver replaces the Android one on the host-test classpath (both define BundledSQLiteDriver).
configurations.matching { it.name.contains("HostTest") }.configureEach {
  exclude(group = "androidx.sqlite", module = "sqlite-bundled-android")
}
tasks.withType<Test>().configureEach {
  maxHeapSize = "4g"
}
