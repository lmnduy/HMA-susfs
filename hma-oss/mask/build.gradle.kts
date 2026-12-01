import com.v7878.zygisk.gradle.ZygoteLoader
import kotlin.io.path.Path

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.com.github.aerathstuff.zygoteloader)
}

android {
    namespace = "org.frknkrc44.hma_oss.mask"

    defaultConfig {
        applicationId = namespace
    }

    sourceSets {
        getByName("main") {
            java {
                // The Hooks/HookTransformer classes come from the vendored vmtools sources, the
                // same way the main zygote module picks them up.
                srcDirs(Path(rootDir.path, "external", "AndroidVMTools", "src", "main", "java"))
            }
        }
    }
}

// ABK STRONGBOX_MASK_MODULE_ABK: a deliberately tiny Zygisk module.
//
// The keystore2 mask has to run inside the target app's process, and the loader only offers a
// build-time package list or "every process".  Loading the full HMA dex (about 900 KB) in every
// process made boot take minutes and killed system_server with an ART SuspendAll timeout, so this
// module carries only the two hooks and no HMA service code at all.  It runs in every process but
// does nothing unless the package is in the hiding scope and not exempt.
//
// It is bundled inside the HMA-OSS module zip and installed as its own module by
// customize.d/50-install-strongbox-mask.sh, so flashing HMA-OSS installs both.
zygisk {
    packages(ZygoteLoader.ALL_PACKAGES)

    id = "hma_strongbox_mask"
    name = "HMA-OSS StrongBox Mask"
    author = "frknkrc44"
    description = "Per-app StrongBox masking (installed with HMA-OSS)"
    entrypoint = "org.frknkrc44.hma_oss.mask.MaskEntry"
    archiveName = "HMA-STRONGBOX-MASK"
    isAddVariantToArchiveName = true
}

dependencies {
    implementation(libs.io.github.vova7878.r8annotations)

    api(androidvmtools.panama.core)
    api(androidvmtools.panama.unsafe)
    api(androidvmtools.panama.llvm)

    implementation(androidvmtools.sun.cleaner)
}
