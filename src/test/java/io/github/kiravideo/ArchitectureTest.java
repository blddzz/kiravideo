package io.github.kiravideo;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import io.github.kiravideo.infra.redis.RedisHaConnections;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@AnalyzeClasses(
        packages = "io.github.kiravideo",
        importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final Set<String> ALLOWED_PROFILES =
            Set.of("!worker", "worker", RedisHaConnections.CACHE_PROFILE);
    private static final Pattern VIDEO_WRITE_OR_LOCK_SQL =
            Pattern.compile(
                    "(?is)\\b(?:update\\s+videos|insert\\s+into\\s+videos|delete\\s+from\\s+videos)\\b"
                            + "|\\bfrom\\s+videos\\b[^;\"\\)]*\\bfor\\s+(?:update|share)\\b");
    private static final Pattern PROCESSING_TASKS_SQL =
            Pattern.compile("(?i)\\bprocessing_tasks\\b");

    @ArchTest
    static final ArchRule infraDoesNotDependOnBusinessModules =
            noClasses()
                    .that()
                    .resideInAPackage("io.github.kiravideo.infra..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(
                            "io.github.kiravideo.account..",
                            "io.github.kiravideo.ai..",
                            "io.github.kiravideo.media..",
                            "io.github.kiravideo.task..",
                            "io.github.kiravideo.upload..",
                            "io.github.kiravideo.video..");

    @ArchTest
    static final ArchRule accountDoesNotDependOnOtherBusinessModules =
            noClasses()
                    .that()
                    .resideInAPackage("io.github.kiravideo.account..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(
                            "io.github.kiravideo.ai..",
                            "io.github.kiravideo.media..",
                            "io.github.kiravideo.task..",
                            "io.github.kiravideo.upload..",
                            "io.github.kiravideo.video..");

    @ArchTest
    static final ArchRule videoCacheIsInternalToVideoPackage =
            noClasses()
                    .that()
                    .resideOutsideOfPackage("io.github.kiravideo.video..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("io.github.kiravideo.video.cache..");

    @ArchTest
    static final ArchRule workerMediaToolsAreNotPulledIntoApi =
            noClasses()
                    .that(not(effectiveProfile("worker")))
                    .and(not(belongingTo("io.github.kiravideo.media.MediaTools")))
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName("io.github.kiravideo.media.MediaTools");

    @ArchTest
    static final ArchRule restControllersMustRunOutsideWorker =
            classes().that().areAnnotatedWith(RestController.class).should(haveProfile("!worker"));

    @ArchTest
    static final ArchRule videoMapperStaysInsideVideoPackage =
            noClasses()
                    .that()
                    .resideOutsideOfPackage("io.github.kiravideo.video..")
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName("io.github.kiravideo.video.VideoMapper");

    @ArchTest
    static final ArchRule redissonClientStaysInInfraRedis =
            noClasses()
                    .that()
                    .resideOutsideOfPackage("io.github.kiravideo.infra.redis..")
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName("org.redisson.api.RedissonClient");

    @ArchTest
    static final ArchRule redissonPackagesStayOutOfOtherBusinessModules =
            noClasses()
                    .that()
                    .resideOutsideOfPackage("io.github.kiravideo.infra.redis..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("org.redisson..");

    @ArchTest
    static final ArchRule featureObjectProviderIsForbidden =
            noClasses()
                    .that()
                    .doNotHaveFullyQualifiedName("io.github.kiravideo.ai.SubtitleModels")
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName("org.springframework.beans.factory.ObjectProvider");

    @ArchTest
    static final ArchRule jdbcTemplateIsForbidden =
            noClasses()
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName("org.springframework.jdbc.core.JdbcTemplate");

    @ArchTest
    static final ArchRule primaryReadBudgetStaysBehindPrimaryReadsInterface =
            noClasses()
                    .that()
                    .resideOutsideOfPackage("io.github.kiravideo.infra.database..")
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName("io.github.kiravideo.infra.database.PrimaryReadBudget");

    @ArchTest
    static void profilesRemainRestrictedToProcessAndHaRoles(JavaClasses classes) {
        var violations = new java.util.ArrayList<String>();
        for (var javaClass : classes) {
            javaClass
                    .tryGetAnnotationOfType(Profile.class)
                    .ifPresent(
                            profile -> {
                                if (!isAllowedProfile(profile)) {
                                    violations.add(
                                            javaClass.getName()
                                                    + " uses @Profile"
                                                    + Arrays.toString(profile.value()));
                                }
                            });
            for (var method : javaClass.getMethods()) {
                method.tryGetAnnotationOfType(Profile.class)
                        .ifPresent(
                                profile -> {
                                    if (!isAllowedProfile(profile)) {
                                        violations.add(
                                                method.getFullName()
                                                        + " uses @Profile"
                                                        + Arrays.toString(profile.value()));
                                    }
                                });
            }
        }
        assertThat(violations)
                .as("Feature flags must use kiravideo.features.*, not custom @Profile values")
                .isEmpty();
    }

    @ArchTest
    static void directVideoWritesAndLocksStayInsideVideoPackage(JavaClasses classes)
            throws IOException {
        Path sourceRoot = Path.of("src/main/java/io/github/kiravideo");
        if (!Files.isDirectory(sourceRoot)) {
            return;
        }
        var violations = new java.util.ArrayList<String>();
        try (var stream = Files.walk(sourceRoot)) {
            for (Path file : stream.filter(path -> path.toString().endsWith(".java")).toList()) {
                String relative = sourceRoot.relativize(file).toString().replace('\\', '/');
                if (relative.startsWith("video/")) {
                    continue;
                }
                String content = Files.readString(file);
                if (VIDEO_WRITE_OR_LOCK_SQL.matcher(content).find()) {
                    violations.add(relative);
                }
            }
        }
        assertThat(violations)
                .as("Writes and FOR UPDATE/SHARE locks on videos must go through video package")
                .isEmpty();
    }

    @ArchTest
    static void processingTasksSqlStaysInsideTaskPackage(JavaClasses classes) throws IOException {
        Path sourceRoot = Path.of("src/main/java/io/github/kiravideo");
        if (!Files.isDirectory(sourceRoot)) {
            return;
        }
        var violations = new java.util.ArrayList<String>();
        try (var stream = Files.walk(sourceRoot)) {
            for (Path file : stream.filter(path -> path.toString().endsWith(".java")).toList()) {
                String relative = sourceRoot.relativize(file).toString().replace('\\', '/');
                if (relative.startsWith("task/")) {
                    continue;
                }
                String content = Files.readString(file);
                if (PROCESSING_TASKS_SQL.matcher(content).find()) {
                    violations.add(relative);
                }
            }
        }
        assertThat(violations)
                .as("SQL references to processing_tasks must stay inside task package")
                .isEmpty();
    }

    @ArchTest
    static void testFixturesAreNotAutoScannedAsSpringComponents(JavaClasses ignored) {
        JavaClasses testClasses =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.ONLY_INCLUDE_TESTS)
                        .importPackages("io.github.kiravideo");
        assertThat(testClasses)
                .as("Expected test classes to be imported for test-fixture component scan check")
                .isNotEmpty();

        var violations = new java.util.ArrayList<String>();
        for (var javaClass : testClasses) {
            if (javaClass.isInterface()
                    || javaClass.getModifiers().contains(JavaModifier.ABSTRACT)
                    || javaClass.isAnonymousClass()
                    || javaClass.isLocalClass()) {
                continue;
            }
            boolean independent =
                    javaClass.isTopLevelClass()
                            || javaClass.getModifiers().contains(JavaModifier.STATIC);
            if (!independent) {
                continue;
            }
            if (javaClass.isMetaAnnotatedWith(Component.class)
                    && !javaClass.isMetaAnnotatedWith(TestComponent.class)) {
                violations.add(javaClass.getName());
            }
        }
        assertThat(violations)
                .as(
                        "Test fixtures must not be top-level or static Spring @Component"
                                + " stereotypes (use non-static inner classes or @TestConfiguration)")
                .isEmpty();
    }

    private static boolean isAllowedProfile(Profile profile) {
        return profile.value().length == 1 && ALLOWED_PROFILES.contains(profile.value()[0]);
    }

    private static DescribedPredicate<JavaClass> not(DescribedPredicate<JavaClass> delegate) {
        return DescribedPredicate.not(delegate);
    }

    private static DescribedPredicate<JavaClass> belongingTo(String outerClassName) {
        return new DescribedPredicate<>("belonging to %s", outerClassName) {
            @Override
            public boolean test(JavaClass input) {
                String name = input.getName();
                return name.equals(outerClassName) || name.startsWith(outerClassName + "$");
            }
        };
    }

    private static DescribedPredicate<JavaClass> effectiveProfile(String expected) {
        return new DescribedPredicate<>("effectively @Profile(\"%s\")", expected) {
            @Override
            public boolean test(JavaClass input) {
                var current = input;
                while (current != null) {
                    boolean matched =
                            current.tryGetAnnotationOfType(Profile.class)
                                    .map(
                                            profile ->
                                                    Arrays.asList(profile.value())
                                                            .equals(List.of(expected)))
                                    .orElse(false);
                    if (matched) {
                        return true;
                    }
                    current = current.getEnclosingClass().orElse(null);
                }
                return false;
            }
        };
    }

    private static ArchCondition<JavaClass> haveProfile(String expected) {
        DescribedPredicate<JavaClass> predicate = effectiveProfile(expected);
        return new ArchCondition<>("be annotated with @Profile(\"" + expected + "\")") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                boolean matched = predicate.test(item);
                events.add(
                        new SimpleConditionEvent(
                                item,
                                matched,
                                item.getName() + " does not have @Profile(\"" + expected + "\")"));
            }
        };
    }
}
