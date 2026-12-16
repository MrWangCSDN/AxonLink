package com.axonlink.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class Neo4jStaticImportTest {
    @TempDir Path sources;
    private String callerDeclaration = "class Caller";
    private final Neo4jGraphBuilder builder = new Neo4jGraphBuilder(
            null, null, null, null, null, null, null, null, null, null, null, null);

    private static final String UTILITY = """
            package demo.util;
            public class UnitCardUtil {
                public static void check(String card, String account, String sub, int flag) {
                    if (card == null) throw CardError.Card.E2012();
                    if (account == null) throw CardError.Card.E2013();
                }
                public static void unused() { throw CardError.Card.E1009(); }
            }
            """;

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> edges(String imports, String methods, String... utilities) throws IOException {
        ReflectionTestUtils.setField(builder, "includePackages", "demo.");
        Path caller = Files.writeString(sources.resolve("Caller.java"),
                "package demo.entry;\n" + imports + "\n" + callerDeclaration + " {\n" + methods + "\n}");
        ReflectionTestUtils.invokeMethod(builder, "parseDeclarations", caller);
        for (int i = 0; i < utilities.length; i++) {
            Path file = Files.writeString(sources.resolve("Utility" + i + ".java"), utilities[i]);
            ReflectionTestUtils.invokeMethod(builder, "parseDeclarations", file);
        }
        ReflectionTestUtils.invokeMethod(builder, "parseCalls", caller);
        return (List<Map<String, Object>>) ReflectionTestUtils.getField(builder, "callsEdges");
    }

    @ParameterizedTest
    @ValueSource(strings = {"check", "*"})
    void importedCallTargetsOnlyTheCalledUtilityMethod(String member) throws IOException {
        assertThat(edges("import static demo.util.UnitCardUtil." + member + ";",
                "void run() { check(null, null, null, 1); }", UTILITY))
                .containsExactly(Map.of("callerSig", "demo.entry.Caller#run()", "type", "CALLS",
                        "targetFqn", "demo.util.UnitCardUtil", "methodName", "check", "lineNo", 4));
    }

    @Test
    void ordinaryClassQualifiedCallRemainsUnchanged() throws IOException {
        assertThat(edges("import demo.util.UnitCardUtil;",
                "void run() { UnitCardUtil.check(null, null, null, 1); }", UTILITY))
                .extracting(e -> e.get("targetFqn")).containsExactly("demo.util.UnitCardUtil");
    }

    @Test
    void localMethodShadowsStaticImport() throws IOException {
        assertThat(edges("import static demo.util.UnitCardUtil.check;",
                "void run() { check(null, null, null, 1); } void check(String c,String a,String s,int f) {}", UTILITY))
                .containsExactly(Map.of("callerSig", "demo.entry.Caller#run()", "type", "SELF_CALLS",
                        "targetFqn", "demo.entry.Caller", "methodName", "check", "lineNo", 4));
    }

    @Test
    void importAloneNeverMakesAThrowReachable() throws IOException {
        assertThat(edges("import static demo.util.UnitCardUtil.*;", "void run() {}", UTILITY)).isEmpty();
    }

    @Test
    void explicitImportWinsOverWildcardRegardlessOfOrder() throws IOException {
        assertThat(edges("import static demo.other.Second.*; import static demo.util.UnitCardUtil.check;",
                "void run() { check(null,null,null,1); }", UTILITY,
                "package demo.other; public class Second { public static void check(String x,String y,String z,int f) {} }"))
                .extracting(e -> e.get("targetFqn")).containsExactly("demo.util.UnitCardUtil");
    }

    @Test
    void wildcardCandidatesMustHaveCompatibleArityAndSupportVarargs() throws IOException {
        assertThat(edges("import static demo.other.Second.*; import static demo.util.UnitCardUtil.*;",
                "void run() { check(1,2); }", UTILITY,
                "package demo.other; public class Second { public static void check(int a, int... ids) {} }"))
                .extracting(e -> e.get("targetFqn")).containsExactly("demo.other.Second");
    }

    @Test
    void ambiguousWildcardDoesNotAttributeBothUtilities() throws IOException {
        assertThat(edges("import static demo.other.Second.*; import static demo.util.UnitCardUtil.*;",
                "void run() { check(null,null,null,1); }", UTILITY,
                "package demo.other; public class Second { public static void check(String x,String y,String z,int f) {} }"))
                .noneMatch(e -> "CALLS".equals(e.get("type")));
    }

    @Test
    void unrelatedAndInaccessibleMethodsAreNotCandidates() throws IOException {
        assertThat(edges("import static demo.other.Second.*; import static demo.util.UnitCardUtil.*;",
                "void run() { check(null,null,null,1); }", UTILITY,
                "package demo.other; public class Second { private static void check(Object... v) {} public void check(String c,String a,String s,int f) {} }"))
                .extracting(e -> e.get("targetFqn")).containsExactly("demo.util.UnitCardUtil");
    }

    @Test
    void unrelatedStaticImportDoesNotRetargetSelfCallsOrOtherUtilities() throws IOException {
        assertThat(edges("import static demo.util.UnitCardUtil.unused;",
                "void run() { check(null,null,null,1); } void check(String c,String a,String s,int f) {}", UTILITY))
                .extracting(e -> e.get("type")).containsExactly("SELF_CALLS");
    }

    @Test
    void explicitImportOutsideTheGraphDoesNotRedirectToIncludedWildcard() throws IOException {
        assertThat(edges("import static external.Other.check; import static demo.util.UnitCardUtil.*;",
                "void run() { check(null,null,null,1); }", UTILITY,
                "package external; public class Other { public static void check(String c,String a,String s,int f) {} }"))
                .noneMatch(e -> "CALLS".equals(e.get("type")));
    }

    @Test
    void inheritedHelperShadowsWildcardImport() throws IOException {
        callerDeclaration = "class Caller extends Base";
        Path parent = Files.writeString(sources.resolve("Base.java"), """
                package demo.entry;
                class Base { protected void check(String c,String a,String s,int f) {} }
                """);
        ReflectionTestUtils.setField(builder, "includePackages", "demo.");
        ReflectionTestUtils.invokeMethod(builder, "parseDeclarations", parent);
        assertThat(edges("import static demo.util.UnitCardUtil.*;",
                "void run() { check(null,null,null,1); }", UTILITY))
                .noneMatch(e -> "demo.util.UnitCardUtil".equals(e.get("targetFqn")));
    }

    @Test
    void aNewBuildDoesNotReuseADeletedUtilityDeclaration() throws IOException {
        String imports = "import static demo.util.UnitCardUtil.*;";
        String call = "void run() { check(null,null,null,1); }";
        assertThat(edges(imports, call, UTILITY))
                .extracting(e -> e.get("targetFqn")).containsExactly("demo.util.UnitCardUtil");
        ReflectionTestUtils.invokeMethod(builder, "clearBuffers");
        assertThat(edges(imports, call)).noneMatch(e -> "CALLS".equals(e.get("type")));
    }

    @Test
    void staticMethodsOnPublicInterfacesAreVisibleAcrossPackages() throws IOException {
        assertThat(edges("import static demo.util.Contract.*;", "void run() { verify(); }",
                "package demo.util; public interface Contract { static void verify() {} }"))
                .extracting(e -> e.get("targetFqn")).containsExactly("demo.util.Contract");
    }
}
