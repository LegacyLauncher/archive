package net.legacylauncher.minecraft.launcher;

import net.legacylauncher.util.shared.JavaVersion;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Java4ShellMitigationTest {
    @Test
    void addsBase64MitigationOnX86_64WithAvx512() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, true, () -> Arrays.asList(
                "flags: fpu vme de pse tsc msr pae mce cx8 apic sep mtrr pge mca cmov avx2 avx512f avx512bw avx512vbmi"
        ));

        assertEquals(Arrays.asList("-XX:-UseBASE64Intrinsics"), args);
    }

    @Test
    void respectsExistingUseBase64IntrinsicsArgument() {
        List<String> args = new ArrayList<>(Arrays.asList("-XX:+UseBASE64Intrinsics"));

        Java4ShellMitigation.apply(args, true, () -> {
            throw new AssertionError("CPU features must not be queried when UseBASE64Intrinsics is already set");
        });

        assertEquals(Arrays.asList("-XX:+UseBASE64Intrinsics"), args);
    }

    @Test
    void skipsX86_64WithoutAvx512() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, true, () -> Arrays.asList(
                "PF_AVX_INSTRUCTIONS_AVAILABLE",
                "PF_AVX2_INSTRUCTIONS_AVAILABLE"
        ));

        assertEquals(0, args.size());
    }

    @Test
    void recognizesWindowsAvx512FeatureName() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, true, () -> Arrays.asList(
                "PF_AVX2_INSTRUCTIONS_AVAILABLE",
                "PF_AVX512F_INSTRUCTIONS_AVAILABLE"
        ));

        assertEquals(Arrays.asList("-XX:-UseBASE64Intrinsics"), args);
    }

    @Test
    void skipsNonX86_64WithoutQueryingCpu() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, false, () -> {
            throw new AssertionError("CPU features must not be queried on non-x86_64");
        });

        assertEquals(0, args.size());
    }

    @Test
    void addsBase64MitigationWhenFeatureDetectionReturnsNoData() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, true, Arrays::asList);

        assertEquals(Arrays.asList("-XX:-UseBASE64Intrinsics"), args);
    }

    @Test
    void addsBase64MitigationWhenFeatureDetectionFails() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, true, () -> {
            throw new IllegalStateException("detection failed");
        });

        assertEquals(Arrays.asList("-XX:-UseBASE64Intrinsics"), args);
    }

    @Test
    void identifiesAffectedJavaVersions() {
        for (String version : Arrays.asList(
                "17.0.20",
                "17.0.21+9",
                "17.0.21.0.3",
                "21.0.13",
                "25.0.5+8",
                "27.0.1.0.3"
        )) {
            assertTrue(Java4ShellMitigation.isAffected(JavaVersion.parse(version)), version);
        }
        assertTrue(Java4ShellMitigation.isAffected(JavaVersion.UNKNOWN));
    }

    @Test
    void identifiesFixedAndUnaffectedJavaVersions() {
        for (String version : Arrays.asList(
                "1.8.0_511",
                "11.0.33",
                "16.0.2",
                "17.0.21.1",
                "17.0.22",
                "21.0.13.1+4",
                "21.0.14",
                "25.0.5.1",
                "25.0.6",
                "27.0.1.1",
                "27.0.2",
                "28"
        )) {
            assertFalse(Java4ShellMitigation.isAffected(JavaVersion.parse(version)), version);
        }
    }

    @Test
    void skipsFixedJavaVersionWithoutQueryingCpu() {
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, JavaVersion.parse("21.0.13.1"), true, () -> {
            throw new AssertionError("CPU features must not be queried on a fixed Java version");
        });

        assertEquals(0, args.size());
    }

    @Test
    void matchesCurrentCpuFeatureFlags() {
        List<String> featureFlags = new oshi.SystemInfo().getHardware().getProcessor().getFeatureFlags();
        List<String> args = new ArrayList<>();

        Java4ShellMitigation.apply(args, JavaVersion.getCurrent());

        boolean expected = Java4ShellMitigation.isAffected(JavaVersion.getCurrent())
                && net.legacylauncher.util.OS.Arch.x64.isCurrent()
                && (featureFlags.isEmpty() || featureFlags.stream()
                .anyMatch(flags -> flags.toLowerCase(java.util.Locale.ROOT).contains("avx512")));
        assertEquals(expected, args.contains("-XX:-UseBASE64Intrinsics"));
    }
}
