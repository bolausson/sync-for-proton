import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import java.io.FileInputStream
import java.util.Properties
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

plugins {
    id("com.android.application")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
}

// Release signing material is read from a gitignored keystore.properties at the
// repo root (never committed). Without it (e.g. CI with no secrets), release
// builds are simply unsigned; debug builds are unaffected.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
val hasKeystore = keystorePropertiesFile.exists()
if (hasKeystore) {
    FileInputStream(keystorePropertiesFile).use { keystoreProperties.load(it) }
}

android {
    namespace = "me.proton.sync"
    compileSdk = 37

    defaultConfig {
        applicationId = "me.proton.sync"
        minSdk = 29
        targetSdk = 37
        versionCode = 203002
        versionName = "2.3.2"
    }

    // Needed only so AGP can find llvm-objcopy for `debugSymbolLevel` below. There is no
    // externalNativeBuild here (libgojni.so arrives prebuilt in libs/gopenpgpbridge.aar), and
    // without this the symbol-extraction task runs and silently emits nothing. Same NDK the
    // bridge is built with, see native/gopenpgp-bridge/build-aar.sh.
    ndkVersion = "27.3.13750724"

    androidResources {
        localeFilters += listOf(
            "en", "de", "fr", "es", "it", "pt", "nl", "pl", "cs", "ro", "hu",
            "sv", "da", "nb", "fi", "el", "bg", "hr", "sk", "sl", "et", "lv", "lt", "ga", "mt"
        )
    }

    // The Play bundle keeps every language in its base APK (2.2.10, B-034). With Play's default language splits a Play
    // install gets only the languages of the phone's own list, so a language picked in the app's Language row (any of
    // the 25 above, phone list or not) could show in English there; the direct APK always held all of them. Density
    // and ABI splits stay. The cost is the other languages' strings on every Play install, kept to the 25 above by
    // localeFilters. Nothing else in the build reads language splits: no on-demand language install (of Play Core the
    // Play version has only core-common, which its age signals library brings: no split install).
    bundle {
        language {
            enableSplit = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            // Drops resources nothing references. Safe here because nothing is looked up by name:
            // there is no getIdentifier call anywhere in the sources, no res/raw, and the only asset the
            // app adds is THIRD-PARTY-NOTICES.md (bundled below), plain text that names no resource.
            // Those are the three ways a resource stays reachable without R8 being able to see it.
            // It does NOT move Play's DEX optimisation score, which counts code, not resources.
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Ship the GopenPGP bridge's native symbol table inside the AAB so Play Console
            // can symbolicate native crashes instead of showing raw addresses. SYMBOL_TABLE
            // (not FULL) keeps function names without the DWARF debug info, which is what
            // stack traces need and costs far less upload size.
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
        }
    }

    // Per-flavor release signing: play uses the Play upload key; direct
    // uses a dedicated key so the two distributions
    // are isolated. Assigned at flavor level — debug variants keep Android's
    // default debug signing (the debug build type's own signingConfig wins).
    signingConfigs {
        if (hasKeystore) {
            create("playRelease") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("playKeyAlias")
                keyPassword = keystoreProperties.getProperty("playKeyPassword")
            }
            create("directRelease") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("directKeyAlias")
                keyPassword = keystoreProperties.getProperty("directKeyPassword")
            }
        }
    }

    // Distribution flavors. Same applicationId (me.proton.sync) — these are the
    // same app delivered through different channels, not separable installs.
    //  - play:   Google Play, gated by Google Play Billing (proprietary).
    //  - direct: Obtainium/GitHub, gated by a Paddle subscription validated
    //            against spp-license.olausson.de. No Google proprietary deps.
    flavorDimensions += "dist"
    productFlavors {
        create("play") {
            dimension = "dist"
            if (hasKeystore) signingConfig = signingConfigs.getByName("playRelease")
        }
        create("direct") {
            dimension = "dist"
            if (hasKeystore) signingConfig = signingConfigs.getByName("directRelease")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "META-INF/**"
            // ical4j brings its time zones twice and reads only zoneinfo/.
            excludes += "zoneinfo-global/**"
        }
    }

    lint {
        // TypographyDashes asks for en dashes, which no user-facing text may have (tools/scan_user_text.py gates
        // them); following it would break that rule in 25 languages.
        disable += "TypographyDashes"
    }
}

// The licences screen (LicencesActivity) shows THIRD-PARTY-NOTICES.md from the repository root, the notice the
// published source carries too, and with META-INF stripped above it is the only notice an APK has. It is bundled from
// there at build time rather than kept as a copy under src/, so there is one file to keep current, and it is a
// required input: a build without it fails instead of shipping no notice. Line ends become LF, so the asset is the
// same whether the working tree has LF or Windows' CRLF.
abstract class BundleThirdPartyNotices : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val notices: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val source = notices.get().asFile
        val text = source.readText(Charsets.UTF_8).replace("\r\n", "\n")
        outputDir.get().asFile.resolve(source.name).writeText(text, Charsets.UTF_8)
    }
}

/**
 * ical4j 4 calls a few functions of Java that Android has only since 12 or 13, while the app runs from 10 on: in its classes they are replaced with the app's own
 * (calendar.OlderAndroid, which says more). Nothing else is touched. To go when minSdk is 33.
 */
abstract class ForOlderAndroid : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData) = classData.className.startsWith("net.fortuna.ical4j.")

    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                        val own = when {
                            owner == "java/util/stream/Collectors" && name == "toUnmodifiableList" -> descriptor
                            name == "toArray" && descriptor == "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;" && owner in COLLECTIONS ->
                                "(Ljava/util/Collection;Ljava/util/function/IntFunction;)[Ljava/lang/Object;"
                            owner == "java/time/Duration" && name in setOf("toMinutesPart", "toSecondsPart") -> "(Ljava/time/Duration;)I"
                            else -> null
                        }
                        if (own == null) super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
                        else super.visitMethodInsn(Opcodes.INVOKESTATIC, "me/proton/sync/calendar/OlderAndroid", name, own, false)
                    }
                }
        }

    private companion object {
        val COLLECTIONS = setOf("java/util/Collection", "java/util/List", "java/util/Set")
    }
}

androidComponents {
    onVariants { variant ->
        variant.instrumentation.transformClassesWith(ForOlderAndroid::class.java, InstrumentationScope.ALL) {}
        val bundle = tasks.register<BundleThirdPartyNotices>(
            "bundle${variant.name.replaceFirstChar { it.uppercase() }}ThirdPartyNotices"
        ) {
            notices.set(rootProject.layout.projectDirectory.file("THIRD-PARTY-NOTICES.md"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(bundle, BundleThirdPartyNotices::outputDir)
    }
}

// ical4j reads these three as system properties, once, when its class loads. ProtonSyncApp sets them before
// anything parses; the unit tests set them per class, and three test classes parse iCal without setting
// them at all, so how strict the parser was depended on which class ran first. Setting them for the whole
// test JVM removes that ordering. It is also the only lead on a VTimezoneBuilderTest failure that appeared
// once (Antarctica/Troll, "Unparseable date") and never reproduced, so this is a plausible cause removed,
// not a proven fix.
//
// The fourth switches ical4j's OWN time-zone updater off, as the app does for good at start-up
// (IcalTimeZoneUpdates.disable). It has nothing to do with "Update time zones online": that switch chooses the
// app's rule source (TimeZoneRuleSource), fetched by TzurlClient, whose tests run against loopback servers. Never
// set this to "true" to test the switch: that would only bring back ical4j's updater, which sent the phone's
// http.agent to tzurl.org and which 1.11.5 removed. Through ical4j 3.2.14 its own default was on, and every test
// that parsed a TZID without a VTIMEZONE asked www.tzurl.org for that zone whenever the build machine was
// online. IcalTimeZoneUpdatesTest proves the updater stays off, against a loopback server only.
tasks.withType<Test>().configureEach {
    systemProperty("ical4j.parsing.relaxed", "true")
    systemProperty("ical4j.unfolding.relaxed", "true")
    systemProperty("ical4j.compatibility.outlook", "true")
    systemProperty("net.fortuna.ical4j.timezone.update.enabled", "false")
    // ThirdPartyNoticesTest reads the notice at the repository root: an edit to it alone must re-run the tests.
    inputs.file(rootProject.layout.projectDirectory.file("THIRD-PARTY-NOTICES.md"))
        .withPropertyName("thirdPartyNotices")
        .withPathSensitivity(PathSensitivity.NONE)
    // SrpModulusTest compares the pinned modulus key with the bridge test's copy, which no app class compiles.
    inputs.file(rootProject.layout.projectDirectory.file("native/gopenpgp-bridge/modulus_test.go"))
        .withPropertyName("bridgeModulusTest")
        .withPathSensitivity(PathSensitivity.NONE)
    // BackupBridgeTest loads the bridge built for this computer (desktop-jvm.sh), where there is one, and opens an old archive.
    inputs.files(
        fileTree(rootProject.layout.projectDirectory.dir("native/gopenpgp-bridge/desktop")),
        fileTree(rootProject.layout.projectDirectory.dir("native/gopenpgp-bridge/testdata")),
        rootProject.layout.projectDirectory.file("native/gopenpgp-bridge/bridge.go"),
    )
        .withPropertyName("desktopBridge")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // ActiveStatusLineTest, TranslationRegisterTest and PluralFormsTest read every language's strings.xml, and a
    // changed text alone changes no compiled class.
    inputs.files(fileTree("src/main/res") { include("values*/strings.xml") })
        .withPropertyName("stringResources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // ReleaseStringsTest, SubscriptionCardWordingTest, TranslationRegisterTest and PluralFormsTest also read the
    // direct flavour's strings.xml in every
    // language, which the play test task compiles no class from at all.
    inputs.files(fileTree("src/direct/res") { include("values*/strings.xml") })
        .withPropertyName("directStringResources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // NewEventHoldWiringTest reads the main manifest (its <queries>, the receiver's exported flag), which no unit-test
    // classpath entry carries: an edit to it alone must re-run the tests.
    inputs.files("src/main/AndroidManifest.xml")
        .withPropertyName("mainManifest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // PlayBundleLanguagesTest (2.2.10, B-034) reads this build file (the bundle's language splits, localeFilters) and
    // locale_config.xml, neither of which changes a compiled class.
    inputs.files("build.gradle.kts", "src/main/res/xml/locale_config.xml")
        .withPropertyName("buildFileAndLocaleConfig")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // NewPhoneTest (2.2.10) reads the backup rules and every source set's manifest, XmlResourcesUsedTest the names of all
    // of res/xml: none of it changes a compiled class.
    inputs.files(
        fileTree("src/main/res/xml") { include("*.xml") },
        fileTree("src") { include("*/AndroidManifest.xml") },
    )
        .withPropertyName("xmlResourcesAndManifests")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // SettingsViewStateTest and LogAndBackupViewStateTest read two layouts, where moving a control changes no compiled
    // class, and the debug script, which the public source leaves out (files() allows a missing file; the test then
    // skips that check).
    inputs.files("src/main/res/layout/activity_settings.xml", "src/main/res/layout/activity_backup_settings.xml")
        .withPropertyName("viewStateLayouts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(rootProject.layout.projectDirectory.file("tools/debug/sync-debug.sh"))
        .withPropertyName("debugScript")
        .withPathSensitivity(PathSensitivity.NONE)
    // DocsDashesTest (2.2.10) reads our own documents, which change no compiled class. The public source has neither
    // (an empty tree and a missing file are allowed here; the test then skips), but it has the bridge's README.
    inputs.files(
        fileTree(rootProject.layout.projectDirectory.dir("docs")) { include("*.md") },
        rootProject.layout.projectDirectory.file("PRIVACY_POLICY.md"),
        rootProject.layout.projectDirectory.file("native/gopenpgp-bridge/README.md"),
    )
        .withPropertyName("ownDocuments")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // ButtonHyphenationTest and RuleEditorChoicesTest read the app's styles and layouts, where a changed attribute
    // changes no compiled class; ButtonHyphenationTest walks every layout for button toggle groups.
    inputs.files(
        fileTree("src/main/res/layout") { include("*.xml") },
        "src/main/res/values/themes.xml",
        "src/main/res/values/styles.xml",
    )
        .withPropertyName("layoutsAndStyles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

val roomVersion = "2.8.5"

dependencies {
    // AndroidX
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    // SAF tree-URI access for the local data-backup feature: a Worker writes .ics/.vcf/.gpg
    // into a user-chosen folder via a persisted ACTION_OPEN_DOCUMENT_TREE permission, and
    // DocumentFile is needed to create child files/subfolders inside that tree.
    implementation("androidx.documentfile:documentfile:1.1.0")
    // Pin androidx.activity explicitly. The transitively-resolved older version's
    // enableEdgeToEdge() implementation calls the deprecated Window.setStatusBarColor/
    // setNavigationBarColor (flagged by Play on SDK 35). 1.13.0 also re-applies
    // EdgeToEdge on configuration changes.
    // VERIFIED 2026-07-26 by disassembling the shipped v1.6.24 dex: 1.13.0 does NOT
    // remove those calls. EdgeToEdgeApi35 (the impl selected when SDK_INT >= 35) still
    // invokes both setters unconditionally with Color.TRANSPARENT. That is upstream
    // behaviour, unavoidable while we use enableEdgeToEdge(), and harmless because both
    // are documented no-ops at SDK 35+. Do not "fix" it by hand-rolling edge-to-edge.
    implementation("androidx.activity:activity-ktx:1.13.1")

    // Material Design. 1.14.0 guards the Window.setStatusBarColor/
    // setNavigationBarColor calls inside Material's own datepicker behind an
    // SDK_INT < 35 branch; 1.12.0 called them unconditionally and Play flagged it.
    // VERIFIED 2026-07-26 in the shipped v1.6.24 dex (both call sites sit behind
    // `if-ge SDK_INT, 35 -> skip`).
    implementation("com.google.android.material:material:1.14.0")

    // Database encryption at rest. The sync database holds contact names and a complete
    // timeline of calendar start times, which is life metadata for a privacy-focused audience,
    // and Android's own file encryption only protects it while the device is locked.
    implementation("net.zetetic:sqlcipher-android:4.22.0")
    implementation("androidx.sqlite:sqlite:2.7.1")

    // Declared explicitly rather than relied on transitively via Material: the contact filter
    // rule list needs ItemTouchHelper for drag-to-reorder, which ships in this artifact, and a
    // Material upgrade that dropped or moved the transitive dependency would break the build in a
    // confusing place.
    implementation("androidx.recyclerview:recyclerview:1.4.0")

    // Room
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // WorkManager
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    // Hilt
    implementation("com.google.dagger:hilt-android:2.61")
    ksp("com.google.dagger:hilt-compiler:2.61")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Networking (OkHttp + Retrofit)
    // OkHttp stays on 4.x, which Square supports until 2028-08-31: 5.x changes how connections are raced, their ciphers and what is read
    // after a failed send, which the guard against sending twice (UnansweredAttempt) builds on. 4.12.1 blocks compromised certificates.
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    implementation("com.squareup.retrofit2:retrofit:3.0.0")
    implementation("com.squareup.retrofit2:converter-gson:3.0.0")
    implementation("com.google.code.gson:gson:2.15.0")

    // BCrypt for Proton SRP password hashing
    implementation("at.favre.lib:bcrypt:0.10.2")

    // BouncyCastle PROVIDER ONLY (bcprov). All OpenPGP work moved to GopenPGP; bcpg and bcutil
    // are gone with it.
    //
    // Do NOT remove bcprov: BouncyCastleSetup installs it as the JCA provider "BC" because
    // Android 16 (targetSdk 36) drops the platform provider and with it the default KeyStore
    // type "BKS". Without the bundled provider, every OkHttp TLS trust-manager init throws
    // "KeyStoreException: BKS not found" — observed for real on the first Paddle licence check
    // at app start during v1.6.22 bring-up. That is the TLS stack, not OpenPGP.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")

    // GopenPGP via a gomobile binding we build ourselves — see native/gopenpgp-bridge/README.md.
    // BouncyCastle cannot parse Proton's post-quantum (v6) keys: it has no RFC 9980 algorithm IDs
    // (30-36) in its OpenPGP layer, not in 1.80 and not on its main branch as of August 2026.
    // Vendored as a prebuilt AAR so an ordinary build needs no Go toolchain. Rebuild it with
    // build-aar.sh and record the new SHA-256 in app/libs/gopenpgpbridge.aar.sha256;
    // native/gopenpgp-bridge/README.md says what a rebuild does and does not reproduce.
    //
    // NOT me.proton.crypto:android-golib. That prebuilt is GPLv3, and linking it would put this app under GPLv3.
    // GopenPGP itself is MIT, which is exactly why we build our own binding.
    implementation(files("libs/gopenpgpbridge.aar"))

    // vCard parsing
    implementation("com.googlecode.ez-vcard:ez-vcard:0.12.1")

    // iCalendar parsing
    implementation("org.mnode.ical4j:ical4j:4.5.2")
    implementation("org.slf4j:slf4j-nop:2.0.20") // silence ical4j's SLF4J warnings

    // Google Play Billing (subscriptions) — play flavor only; must not leak into the
    // direct (Obtainium/Paddle) build, which carries no Google proprietary code.
    // Play takes 8.x until 2027-08-31 and 9.x after it.
    "playImplementation"("com.android.billingclient:billing-ktx:9.2.1")

    // Google Play Age Signals (2.2.10, B-002): the Play version asks Google Play once for the user's age signal where a
    // law makes every app ask its store (California from January 2027), and uses the answer for nothing (AgeSignalCheck).
    // play flavor only, like Billing: Google gives the signal only to apps it updates, and the direct build carries no
    // Google proprietary code. 0.0.6 is the newest there is (2026-12-21; Google has only 0.0.x versions so far). It
    // ships no R8 rules and needs none: it looks nothing up by name, its two activities are in its manifests (which
    // keeps them), and the Play Store finds its binder by a string.
    "playImplementation"("com.google.android.play:age-signals:0.0.6")

    // Google Play In-App Review (2.2.15, B-112): the Play version asks Google Play now and then to offer its own rating card
    // (rating.RatingRequester). play flavor only, like the two above. 2.0.2 is the newest (2026-12-24); it brings nothing
    // that those do not, declares no permission and no activity, and ships no R8 rules, as it looks nothing up by name.
    "playImplementation"("com.google.android.play:review:2.0.2")

    // Testing
    testImplementation("junit:junit:4.13.2")
    // Android's org.json is a stub in plain JVM tests; the real one lets the backup model be tested.
    testImplementation("org.json:json:20240303")
    // A real SQLite for the database migrations' tests (SyncDatabase), the version Room's compiler already uses.
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")
}
