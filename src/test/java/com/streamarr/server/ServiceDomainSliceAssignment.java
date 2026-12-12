package com.streamarr.server;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.library.dependencies.SliceAssignment;
import com.tngtech.archunit.library.dependencies.SliceIdentifier;

record ServiceDomainSliceAssignment(String rootPackage) implements SliceAssignment {

  @Override
  public SliceIdentifier getIdentifierOf(JavaClass javaClass) {
    var packageName = javaClass.getPackageName();
    if (packageName.equals(rootPackage)) {
      return SliceIdentifier.of(rootPackage);
    }

    if (!packageName.startsWith(rootPackage + ".")) {
      return SliceIdentifier.ignore();
    }

    return SliceIdentifier.of(packageName.substring(rootPackage.length() + 1).split("\\.", 2)[0]);
  }

  @Override
  public String getDescription() {
    return rootPackage + " and its immediate subpackages";
  }
}
