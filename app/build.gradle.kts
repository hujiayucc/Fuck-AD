import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
}

kotlin {
    jvmToolchain(17)
}

// An absent trust anchor keeps the official feed disabled. Invalid keys must never ship.
fun validateRulePublicKey(value: String) {
    if (value.isEmpty()) return
    val valid = runCatching {
        val encoded = Base64.getDecoder().decode(value)
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) as ECPublicKey
        val expected = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val actual = key.params
        actual.curve == expected.curve && actual.generator == expected.generator &&
            actual.order == expected.order && actual.cofactor == expected.cofactor &&
            key.encoded.contentEquals(encoded) && Base64.getEncoder().encodeToString(encoded) == value
    }.getOrDefault(false)
    require(valid) { "FKAD_RULE_PUBLIC_KEY must be a Base64 X.509 DER public key on P-256" }
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.isFile) {
    keystorePropertiesFile.inputStream().use(keystoreProperties::load)
}

val isolatedDeviceTest = providers.gradleProperty("isolatedDeviceTest").orNull == "true"

val releaseSigningPropertyNames = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val hasReleaseSigningConfig = keystorePropertiesFile.isFile &&
    releaseSigningPropertyNames.all { !keystoreProperties.getProperty(it).isNullOrBlank() } &&
    rootProject.file(keystoreProperties.getProperty("storeFile")).isFile
val sourceDateEpoch = providers.environmentVariable("SOURCE_DATE_EPOCH").orNull
val buildTimeMillis = sourceDateEpoch?.let { value ->
    val epochSeconds = requireNotNull(value.toLongOrNull()) {
        "SOURCE_DATE_EPOCH must be an integer number of seconds"
    }
    Math.multiplyExact(epochSeconds, 1_000L)
} ?: System.currentTimeMillis()

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    doLast {
        check(hasReleaseSigningConfig) {
            "Release signing requires keystore.properties with storeFile, storePassword, keyAlias, " +
                "keyPassword, and an existing keystore file"
        }
    }
}

@CacheableTask
abstract class GenerateXposedScopeListTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scopesFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        val configuredPackageNames = scopesFile.get().asFile.readLines(Charsets.UTF_8)
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        check(configuredPackageNames.isNotEmpty()) {
            "No Xposed scope packages found in ${scopesFile.get().asFile}"
        }
        check(configuredPackageNames.size == configuredPackageNames.distinct().size) {
            "Duplicate Xposed scope packages found in ${scopesFile.get().asFile}"
        }
        check(configuredPackageNames.all(packageNamePattern::matches)) {
            "Invalid Xposed scope package found in ${scopesFile.get().asFile}"
        }
        val packageNames = configuredPackageNames.sorted()
        check(configuredPackageNames == packageNames) {
            "Xposed scope packages must be sorted in ${scopesFile.get().asFile}"
        }

        val scopeList = outputDirectory.get().file("META-INF/xposed/scope.list").asFile
        scopeList.parentFile.mkdirs()
        scopeList.writeText(
            packageNames.joinToString(separator = "\n", postfix = "\n"),
            Charsets.UTF_8
        )
    }
}

abstract class VerifyXposedApkTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val javaInitFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val modulePropFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val generatedScopeFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val builtArtifacts = checkNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
            "Unable to load APK output metadata from ${apkDirectory.get().asFile}"
        }
        val apks = builtArtifacts.elements.map { it.path.toFile() }
        check(apks.isNotEmpty()) {
            "No APK outputs found for ${builtArtifacts.variantName} in ${apkDirectory.get().asFile}"
        }
        check(apks.all { it.isFile }) {
            "APK output metadata references a missing file: ${apks.filterNot { it.isFile }}"
        }

        val expectedJavaInit = javaInitFile.get().asFile.readText(Charsets.UTF_8)
        val moduleEntries = expectedJavaInit.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toList()
        check(moduleEntries == listOf("com.hujiayucc.hook.ModuleMain")) {
            "java_init.list must contain only com.hujiayucc.hook.ModuleMain"
        }

        val expectedEntries = mapOf(
            "META-INF/xposed/java_init.list" to expectedJavaInit,
            "META-INF/xposed/module.prop" to modulePropFile.get().asFile.readText(Charsets.UTF_8),
            "META-INF/xposed/scope.list" to generatedScopeFile.get().asFile.readText(Charsets.UTF_8)
        )
        val moduleProperties = Properties().apply {
            modulePropFile.get().asFile.reader(Charsets.UTF_8).use(::load)
        }
        val minApiVersion = checkNotNull(moduleProperties.getProperty("minApiVersion")?.toIntOrNull()) {
            "Xposed minApiVersion must be an integer"
        }
        val targetApiVersion = checkNotNull(moduleProperties.getProperty("targetApiVersion")?.toIntOrNull()) {
            "Xposed targetApiVersion must be an integer"
        }
        check(targetApiVersion == 102) {
            "Modern Xposed targetApiVersion must be 102"
        }
        check(minApiVersion > 0) {
            "Xposed minApiVersion must be positive"
        }
        check(minApiVersion <= targetApiVersion) {
            "Xposed minApiVersion must not exceed targetApiVersion"
        }
        check(moduleProperties.getProperty("staticScope") == "false") {
            "Xposed staticScope must be false"
        }

        apks.forEach { apk ->
            ZipFile(apk).use { zip ->
                listOf("AndroidManifest.xml", "resources.arsc").forEach { entryName ->
                    check(zip.getEntry(entryName)?.size?.let { it > 0L } == true) {
                        "$apk is missing required Android package entry $entryName"
                    }
                }
                expectedEntries.forEach { (entryName, expectedContent) ->
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory && it.name == entryName }
                        .toList()
                    check(entries.size == 1) {
                        "$apk must contain exactly one $entryName, found ${entries.size}"
                    }
                    val actualContent = zip.getInputStream(entries.single())
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    check(actualContent == expectedContent) {
                        "$entryName in $apk does not match its configured source"
                    }
                }
            }
        }
    }
}

val xposedMetadataSourceDir = layout.projectDirectory.dir("src/main/resources/META-INF/xposed")
val xposedScopesFile = layout.projectDirectory.file("src/main/xposed/scopes.txt")

android {
    namespace = "com.hujiayucc.hook"
    compileSdk = 37

    signingConfigs {
        create("release") {
            if (hasReleaseSigningConfig) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
            enableV1Signing = false
            enableV2Signing = false
            enableV3Signing = true
            enableV4Signing = true
        }

        getByName("debug") {
            enableV1Signing = false
            enableV2Signing = false
            enableV3Signing = true
            enableV4Signing = true
        }
    }

    defaultConfig {
        applicationId = "com.hujiayucc.hook"
        minSdk = 30
        targetSdk = 37
        versionCode = 10800
        versionName = "3.0.8"
        val rulesKey = providers.gradleProperty("FKAD_RULE_PUBLIC_KEY")
            .orElse(providers.environmentVariable("FKAD_RULE_PUBLIC_KEY")).getOrElse("").trim()
        validateRulePublicKey(rulesKey)
        buildConfigField("String", "RULE_PUBLIC_KEY", "\"$rulesKey\"")
        buildConfigField("Long", "BUILD_TIME", "${buildTimeMillis}L")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Per-app language selection must also work after installing from a bundle.
    bundle {
        language { enableSplit = false }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            // 开启资源压缩
            isShrinkResources = true
            // 版本后缀
            // versionNameSuffix = "-release"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")

            signingConfig = if (hasReleaseSigningConfig) signingConfigs.getByName("release") else null
        }

        // Explicit unsigned hand-off. The existing release variant still requires the keystore.
        create("unsignedRelease") {
            initWith(getByName("release"))
            signingConfig = null
            matchingFallbacks += "release"
        }

        getByName("debug") {
            if (isolatedDeviceTest) {
                applicationIdSuffix = ".verification"
            }
        }
    }
    if (isolatedDeviceTest) {
        sourceSets.getByName("debug").manifest.srcFile("src/verification/AndroidManifest.xml")
    }
    if (providers.gradleProperty("hostTests").isPresent) {
        sourceSets.getByName("test").java.srcDir(rootProject.file("verification/android"))
        testOptions.unitTests.isIncludeAndroidResources = true
        testOptions.unitTests.all {
            it.maxHeapSize = "1400m"
            it.maxParallelForks = 1
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
}

androidComponents {
    onVariants(selector().all()) { variant ->
        val variantName = variant.name
        val capitalizedVariantName = variantName.replaceFirstChar { it.uppercase() }
        val generatedResourcesDir = layout.buildDirectory.dir("generated/xposedMetadata/$variantName")
        val generateScopeList = tasks.register<GenerateXposedScopeListTask>(
            "generate${capitalizedVariantName}XposedScopeList"
        ) {
            scopesFile.set(xposedScopesFile)
            outputDirectory.set(generatedResourcesDir)
        }
        variant.sources.resources?.addGeneratedSourceDirectory(
            generateScopeList,
            GenerateXposedScopeListTask::outputDirectory
        )

        val apkBuiltArtifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
        val verifyApk = tasks.register<VerifyXposedApkTask>("verify${capitalizedVariantName}XposedApk") {
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            builtArtifactsLoader.set(apkBuiltArtifactsLoader)
            javaInitFile.set(xposedMetadataSourceDir.file("java_init.list"))
            modulePropFile.set(xposedMetadataSourceDir.file("module.prop"))
            generatedScopeFile.set(
                generatedResourcesDir.map { it.file("META-INF/xposed/scope.list") }
            )
        }
        tasks.configureEach {
            if (name == "assemble$capitalizedVariantName") {
                dependsOn(verifyApk)
            }
        }
    }
}

tasks.configureEach {
    if (name in setOf("assembleRelease", "bundleRelease", "packageRelease", "packageReleaseBundle", "validateSigningRelease")) {
        dependsOn(verifyReleaseSigning)
    }
}

dependencies {
    implementation(libs.androidx.room.runtime)
    annotationProcessor(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime)
    implementation(libs.bouncycastle)
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.recyclerview)
    implementation(libs.material)
    implementation(libs.rxjava)
    implementation(libs.rxandroid)
    implementation(libs.dexkit)
    implementation(project(":author"))
    implementation(project(":gkd-selector"))

    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    if (providers.gradleProperty("hostTests").isPresent) {
        testImplementation("org.robolectric:robolectric:4.18")
    }
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
