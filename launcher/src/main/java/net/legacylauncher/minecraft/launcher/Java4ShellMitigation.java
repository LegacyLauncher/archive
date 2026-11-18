package net.legacylauncher.minecraft.launcher;

import lombok.extern.slf4j.Slf4j;
import net.legacylauncher.util.OS;
import net.legacylauncher.util.shared.JavaVersion;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

@Slf4j
final class Java4ShellMitigation {
    // Windows exposes AVX512F, but not VBMI, through IsProcessorFeaturePresent.
    // Any AVX-512 feature is therefore a conservative cross-platform signal.
    private static final String JVM_ARGUMENT = "-XX:-UseBASE64Intrinsics";

    private Java4ShellMitigation() {
    }

    static boolean isAffected(JavaVersion javaVersion) {
        if (javaVersion == JavaVersion.UNKNOWN) {
            return true;
        }
        JavaVersion fixedVersion;
        switch (javaVersion.getMajor()) {
            case 17:
                fixedVersion = JavaVersion.parse("17.0.21.1");
                break;
            case 21:
                fixedVersion = JavaVersion.parse("21.0.13.1");
                break;
            case 25:
                fixedVersion = JavaVersion.parse("25.0.5.1");
                break;
            case 27:
                fixedVersion = JavaVersion.parse("27.0.1.1");
                break;
            default:
                return false;
        }
        return javaVersion.compareTo(fixedVersion) < 0;
    }

    static void apply(List<String> args, JavaVersion javaVersion) {
        apply(args, javaVersion, OS.Arch.x64.isCurrent(), () ->
                new oshi.SystemInfo().getHardware().getProcessor().getFeatureFlags()
        );
    }

    static void apply(List<String> args, JavaVersion javaVersion, boolean isX86_64,
                      Supplier<List<String>> featureFlagsSupplier) {
        if (!isAffected(javaVersion)) {
            log.info("Skipping CVE-2026-114938 mitigation: Java {} is not affected", javaVersion.getVersion());
            return;
        }
        apply(args, isX86_64, featureFlagsSupplier);
    }

    static void apply(List<String> args, boolean isX86_64, Supplier<List<String>> featureFlagsSupplier) {
        if (!isX86_64) {
            return;
        }
        String configuredUseBase64Intrinsics = args.stream()
                .filter(arg -> "-XX:+UseBASE64Intrinsics".equals(arg) || JVM_ARGUMENT.equals(arg))
                .findFirst()
                .orElse(null);
        if (configuredUseBase64Intrinsics != null) {
            log.info("Skipping CVE-2026-114938 mitigation: {} is already configured", configuredUseBase64Intrinsics);
            return;
        }
        boolean supportsAvx512;
        try {
            List<String> featureFlags = featureFlagsSupplier.get();
            supportsAvx512 = featureFlags.isEmpty() || featureFlags.stream()
                    .anyMatch(flags -> flags.toLowerCase(Locale.ROOT).contains("avx512"));
        } catch (Exception | LinkageError e) {
            log.warn("Could not detect AVX-512 support; disabling Base64 intrinsics anyway", e);
            supportsAvx512 = true;
        }
        if (supportsAvx512) {
            log.info("Adding {} to mitigate CVE-2026-114938", JVM_ARGUMENT);
            args.add(JVM_ARGUMENT);
        }
    }
}
