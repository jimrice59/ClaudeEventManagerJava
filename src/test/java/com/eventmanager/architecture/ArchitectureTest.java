package com.eventmanager.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RestController;

/**
 * Enforces the layering described in {@code .claude/rules/architecture-overview.md}: REST, web UI
 * and gRPC all go through the service layer, which alone owns persistence. Runs with {@code mvn
 * test}; a violation fails the build with the offending class and line.
 */
@AnalyzeClasses(
    packages = "com.eventmanager",
    importOptions = {ImportOption.DoNotIncludeTests.class})
class ArchitectureTest {

  private static final String[] TRANSPORT_PACKAGES = {
    "com.eventmanager.controller..", "com.eventmanager.web..", "com.eventmanager.grpcserver.."
  };

  @ArchTest
  static final ArchRule transportsDoNotTouchPersistence =
      noClasses()
          .that()
          .resideInAnyPackage(TRANSPORT_PACKAGES)
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("com.eventmanager.repository..", "com.eventmanager.cassandra..")
          .because("REST, web UI and gRPC must share the service layer, not bypass it");

  @ArchTest
  static final ArchRule repositoriesOnlyUsedByServices =
      classes()
          .that()
          .resideInAnyPackage("com.eventmanager.repository..", "com.eventmanager.cassandra..")
          .should()
          .onlyBeAccessed()
          .byAnyPackage(
              "com.eventmanager.repository..",
              "com.eventmanager.cassandra..",
              "com.eventmanager.service..",
              // UserDetailsServiceImpl loads users for Spring Security.
              "com.eventmanager.security..")
          .because("persistence is owned by the service layer");

  @ArchTest
  static final ArchRule servicesDoNotDependOnTransports =
      noClasses()
          .that()
          .resideInAPackage("com.eventmanager.service..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(TRANSPORT_PACKAGES)
          .because("services are shared by every transport and must not know about any of them");

  @ArchTest
  static final ArchRule modelIsSelfContained =
      noClasses()
          .that()
          .resideInAPackage("com.eventmanager.model..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "com.eventmanager.dto..",
              "com.eventmanager.service..",
              "com.eventmanager.repository..",
              "com.eventmanager.controller..",
              "com.eventmanager.web..",
              "com.eventmanager.grpcserver..")
          .because("JPA entities sit at the bottom of the dependency graph");

  @ArchTest
  static final ArchRule restControllersLiveInControllerPackage =
      classes()
          .that()
          .areAnnotatedWith(RestController.class)
          .should()
          .resideInAPackage("com.eventmanager.controller..");

  @ArchTest
  static final ArchRule webControllersLiveInWebPackage =
      classes()
          .that()
          .areAnnotatedWith(Controller.class)
          .should()
          .resideInAPackage("com.eventmanager.web..");

  @ArchTest
  static final ArchRule exceptionsAreUnchecked =
      classes()
          .that()
          .resideInAPackage("com.eventmanager.exception..")
          .and()
          .haveSimpleNameEndingWith("Exception")
          .should()
          .beAssignableTo(RuntimeException.class)
          .because("service exceptions are unchecked and mapped by GlobalExceptionHandler");

  @ArchTest
  static final ArchRule noStandardStreams =
      NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.because("log with @Slf4j instead");

  @ArchTest
  static final ArchRule noJavaUtilLogging =
      NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING.because("log with @Slf4j instead");
}
