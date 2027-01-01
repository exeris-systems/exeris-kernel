/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.persistence;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/** ArchUnit: who may take a connection that leaves interceptor registration open. */
@AnalyzeClasses(packages = "eu.exeris.kernel", importOptions = ImportOption.DoNotIncludeTests.class)
public class CommunityPersistenceArchitectureTest {

    @ArchTest
    static final ArchRule onlyNamedKernelPackagesOpenKernelConnections = classes()
            .that().haveFullyQualifiedName("eu.exeris.kernel.community.persistence.KernelConnections")
            .should().onlyHaveDependentClassesThat().resideInAnyPackage(
                    "eu.exeris.kernel.community.persistence", "eu.exeris.kernel.community.flow")
            .because("a connection from KernelConnections.open does not end interceptor registration. The "
                    + "class is public only because its callers sit in other packages of this module, so "
                    + "each package that needs it is named here.");
}
