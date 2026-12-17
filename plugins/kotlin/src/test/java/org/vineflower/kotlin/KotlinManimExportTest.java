package org.vineflower.kotlin;

import org.jetbrains.java.decompiler.DecompilerTestFixture;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kotlin is not supported by the manim export, but exporting Kotlin classes must not crash or change the output.
 */
public class KotlinManimExportTest {
  private DecompilerTestFixture fixture;

  @AfterEach
  public void tearDown() {
    if (fixture != null) {
      fixture.tearDown();
      fixture = null;
    }
  }

  private String decompile(String name, Path exportDir) throws Exception {
    fixture = new DecompilerTestFixture();
    if (exportDir != null) {
      fixture.setUp(IFernflowerPreferences.MANIM_EXPORT_TARGET, "pkg/" + name, IFernflowerPreferences.MANIM_EXPORT_DIR, exportDir.toString());
    } else {
      fixture.setUp();
    }
    File classFile = fixture.getTestDataDir().resolve("classes/kt/pkg/" + name + ".class").toFile();
    assertTrue(classFile.isFile(), classFile.toString());
    fixture.getDecompiler().addSource(classFile);
    fixture.getDecompiler().decompileContext();
    Path out;
    try (var files = Files.list(fixture.getTargetDir())) {
      out = files.findFirst().orElseThrow();
    }
    String result = Files.readString(out);
    tearDown();
    return result;
  }

  @Test
  public void testExportDoesNotCrash() throws Exception {
    for (String name : new String[]{"TestTryCatchFinally", "TestSmartCasts", "TestTryLoop"}) {
      String plain = decompile(name, null);
      Path dir = Files.createTempDirectory("manim_kt_");
      String exported = decompile(name, dir);
      assertTrue(plain.equals(exported), "export changed the decompiled output of " + name);
      assertTrue(Files.isRegularFile(dir.resolve(name + ".py")), "animation file was not written for " + name);
    }
  }
}
