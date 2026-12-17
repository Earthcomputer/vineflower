package org.jetbrains.java.decompiler.debug;

import org.jetbrains.java.decompiler.DecompilerTestFixture;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class ManimExportTest {
  private DecompilerTestFixture fixture;

  @AfterEach
  public void tearDown() {
    if (fixture != null) {
      fixture.tearDown();
      fixture = null;
    }
  }

  private Path decompile(String className, String target, boolean export) throws IOException {
    fixture = new DecompilerTestFixture();
    Path out = Files.createTempDirectory("manim_export_");
    if (export) {
      fixture.setUp(IFernflowerPreferences.MANIM_EXPORT_TARGET, target, IFernflowerPreferences.MANIM_EXPORT_DIR, out.toString());
    } else {
      fixture.setUp();
    }
    File classFile = fixture.getTestDataDir().resolve("classes/java8/pkg/" + className + ".class").toFile();
    assertTrue(classFile.isFile(), classFile.toString());
    fixture.getDecompiler().addSource(classFile);
    fixture.getDecompiler().decompileContext();
    return out;
  }

  private String decompiledSource(String className) throws IOException {
    return Files.readString(fixture.getTargetDir().resolve(className + ".java"));
  }

  @Test
  public void testClassExport() throws Exception {
    Path out = decompile("TestClassLoop", "pkg/TestClassLoop", true);
    Path py = out.resolve("TestClassLoop.py");
    assertTrue(Files.isRegularFile(py), "animation file was not written");

    String content = Files.readString(py, StandardCharsets.UTF_8);
    assertTrue(content.contains("class DecompilationScene(Scene)"), "runtime missing");
    assertTrue(content.contains("class TestClassLoop_testFinally(DecompilationScene):"), "method scene missing");
    assertTrue(content.contains("class TestClassLoop_testCatch(DecompilationScene):"), "method scene missing");
    assertTrue(content.contains("class TestClassLoop_class(DecompilationScene):"), "class scene missing");
    assertTrue(content.contains("\"name\":\"ProcessStatement\""), "stage missing");
    assertTrue(content.contains("\"name\":\"MergeAllIfs\""), "unchanged stages should be recorded too");
    assertTrue(content.contains("\"name\":\"NormalizeOpcodes\""), "bytecode stages missing");
    assertTrue(content.contains("\"name\":\"BuildControlFlowGraph\""), "control flow graph stages missing");
    assertTrue(content.contains("\"label\":\"Found "), "statement building substeps missing");
    assertTrue(content.contains("\"name\":\"toJava\""), "toJava stage missing");
    assertTrue(content.contains("\"label\":\"End of block\""), "expression building substeps missing");
    assertTrue(content.contains("\"title\":\"stack\""), "expression stack missing");
    assertTrue(content.contains("\"description\":\"The instructions are split"), "stage descriptions missing");
    assertTrue(content.contains("\"style\":\"mark\""), "block boundaries of the control flow graph missing");
    assertFalse(content.contains("<error>"), "debug text failed to render somewhere");

    checkPython(py);
  }

  @Test
  public void testMethodExport() throws Exception {
    Path out = decompile("TestClassLoop", "pkg/TestClassLoop.testFinally", true);
    String content = Files.readString(out.resolve("TestClassLoop.py"), StandardCharsets.UTF_8);
    assertTrue(content.contains("class TestClassLoop_testFinally(DecompilationScene):"));
    assertFalse(content.contains("class TestClassLoop_testCatch(DecompilationScene):"));
    assertTrue(content.contains("class TestClassLoop_class(DecompilationScene):"));
  }

  @Test
  public void testNoExportForOtherClasses() throws Exception {
    Path out = decompile("TestClassLoop", "pkg/SomethingElse", true);
    try (var files = Files.list(out)) {
      assertEquals(0, files.count());
    }
  }

  @Test
  public void testDecompiledOutputUnchanged() throws Exception {
    for (String cls : new String[]{"TestClassLoop", "TestClassSwitch", "TestFinallyThrow", "TestEnhancedForLoops"}) {
      decompile(cls, null, false);
      String plain = decompiledSource(cls);
      tearDown();

      Path out = decompile(cls, "pkg/" + cls, true);
      String exported = decompiledSource(cls);
      tearDown();

      assertEquals(plain, exported, "export changed the decompiled output of " + cls);
      assertTrue(Files.isRegularFile(out.resolve(cls + ".py")));
      checkPython(out.resolve(cls + ".py"));
    }
  }

  /**
   * Checks that the file is valid Python and its data is valid JSON, if python is available.
   */
  private static void checkPython(Path py) throws Exception {
    String script = "import ast, json, re, sys\n"
      + "src = open(sys.argv[1], encoding='utf-8').read()\n"
      + "tree = ast.parse(src)\n"
      + "m = re.search(r\"DATA = json.loads\\(r'''(.*?)'''\\)\", src, re.S)\n"
      + "data = json.loads(m.group(1))\n"
      + "for name, scene in data['scenes'].items():\n"
      + "    frames = scene['frames']\n"
      + "    lines = scene['lines']\n"
      + "    assert all(0 <= i < len(lines) for f in frames for i in f), name\n"
      + "    for ev in scene['events']:\n"
      + "        for st in ev.get('steps', []):\n"
      + "            assert 0 <= st['from'] < len(frames) and 0 <= st['to'] < len(frames), name\n"
      + "    for f, mem in scene.get('memory', {}).items():\n"
      + "        assert 0 <= int(f) < len(frames) and mem['lines'], name\n"
      + "        assert all(0 <= i < len(lines) for i in mem['lines']), name\n"
      + "print('ok')\n";
    Process process;
    try {
      process = new ProcessBuilder("python3", "-c", script, py.toString()).redirectErrorStream(true).start();
    } catch (IOException e) {
      return; // python not available
    }
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      fail("python timed out");
    }
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.exitValue(), output);
  }
}
