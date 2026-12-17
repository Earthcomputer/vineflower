package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.main.ClassesProcessor.ClassNode;
import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.main.decompiler.CancelationManager;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.modules.decompiler.stats.RootStatement;
import org.jetbrains.java.decompiler.struct.StructClass;
import org.jetbrains.java.decompiler.struct.StructMethod;
import org.jetbrains.java.decompiler.util.InterpreterUtil;
import org.jetbrains.java.decompiler.util.TextBuffer;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Entry point of the manim animation export. Records the decompilation stages of the target class or method, and writes
 * a Python file for manim once the class has been written.
 * <p>
 * Methods get one scene each, covering the stages of {@code MethodProcessor}. The class gets one scene covering the
 * class-wide stages that happen after all methods were decompiled.
 */
public final class ManimExporter {
  // Keyed by the qualified name of every class of the root class tree. Classes may be processed on different threads
  // and with different decompiler contexts, so this is static.
  private static final Map<String, ClassSession> SESSIONS = new ConcurrentHashMap<>();

  private ManimExporter() {
  }

  /**
   * The parsed export target.
   *
   * @param className  the internal name of the target class
   * @param methodName the method name, or null for the whole class
   * @param descriptor the method descriptor, or null for any descriptor
   */
  public record Target(String className, @Nullable String methodName, @Nullable String descriptor) {
    public boolean matchesMethod(String cls, String name, String desc) {
      if (!className.equals(cls)) {
        return false;
      }
      return (methodName == null || methodName.equals(name)) && (descriptor == null || descriptor.equals(desc));
    }

    public @Nullable String methodKey() {
      return methodName != null && descriptor != null ? InterpreterUtil.makeUniqueKey(methodName, descriptor) : null;
    }
  }

  /**
   * Parses a target of the form {@code foo/Bar}, {@code foo/Bar.baz} or {@code foo/Bar.baz()V}. Class names may also use
   * dots as package separators if a method is not given.
   */
  public static @Nullable Target parseTarget(@Nullable String str) {
    if (str == null || str.isBlank()) {
      return null;
    }
    str = str.trim();

    int paren = str.indexOf('(');
    String desc = paren >= 0 ? str.substring(paren) : null;
    String head = paren >= 0 ? str.substring(0, paren) : str;

    if (head.contains("/")) {
      // Internal names never contain dots, so a dot after the last slash separates the method name
      int slash = head.lastIndexOf('/');
      int dot = head.indexOf('.', slash);
      if (dot >= 0) {
        return new Target(head.substring(0, dot), head.substring(dot + 1), desc);
      }
      return new Target(head, null, desc);
    }

    // Without slashes, treat dots as package separators, unless a descriptor is given in which case the last segment
    // is the method name
    if (desc != null) {
      int dot = head.lastIndexOf('.');
      if (dot >= 0) {
        return new Target(head.substring(0, dot).replace('.', '/'), head.substring(dot + 1), desc);
      }
    }
    return new Target(head.replace('.', '/'), null, null);
  }

  private static @Nullable Target currentTarget() {
    if (DecompilerContext.getCurrentContext() == null) {
      return null;
    }
    Object dir = DecompilerContext.getProperty(IFernflowerPreferences.MANIM_EXPORT_DIR);
    if (dir == null || dir.toString().isBlank()) {
      return null;
    }
    Object target = DecompilerContext.getProperty(IFernflowerPreferences.MANIM_EXPORT_TARGET);
    return parseTarget(target == null ? null : target.toString());
  }

  // *****************************************************************************
  // session lifecycle
  // *****************************************************************************

  /**
   * Starts a session if the root class tree contains the target class. Called before the class is processed.
   */
  public static void beginClass(ClassNode root) {
    try {
      Target target = currentTarget();
      if (target == null) {
        return;
      }

      List<String> names = new ArrayList<>();
      collectNames(root, names);
      if (!names.contains(target.className())) {
        // "Foo.bar" (without slashes) is read as the class foo/Bar, but may be the method bar of Foo, in the default
        // package (or "foo.Bar.baz" the method baz of foo/Bar)
        int slash = target.className().lastIndexOf('/');
        if (target.methodName() != null || slash < 0 || !names.contains(target.className().substring(0, slash))) {
          return;
        }
        target = new Target(target.className().substring(0, slash), target.className().substring(slash + 1), null);
      }

      File dir = new File(DecompilerContext.getProperty(IFernflowerPreferences.MANIM_EXPORT_DIR).toString());
      ClassSession session = new ClassSession(root, target, dir);
      for (String name : names) {
        SESSIONS.put(name, session);
      }
    } catch (CancelationManager.CanceledException e) {
      throw e;
    } catch (Throwable t) {
      warn("Manim export: failed to start session for " + root.classStruct.qualifiedName, t);
    }
  }

  private static void collectNames(ClassNode node, List<String> names) {
    names.add(node.classStruct.qualifiedName);
    for (ClassNode nested : node.nested) {
      collectNames(nested, names);
    }
  }

  /**
   * Writes the animation file and ends the session. Called after the class has been written.
   */
  public static void endClass(ClassNode root) {
    ClassSession session = SESSIONS.get(root.classStruct.qualifiedName);
    if (session == null || session.root != root) {
      return;
    }
    SESSIONS.values().removeIf(s -> s == session);

    try {
      session.classStage("Final", "", DecompilePhase.WRITING, true);
      session.write();
    } catch (CancelationManager.CanceledException e) {
      throw e;
    } catch (Throwable t) {
      warn("Manim export: failed to write animation for " + root.classStruct.qualifiedName, t);
    }
  }

  // *****************************************************************************
  // method stages
  // *****************************************************************************

  /**
   * Returns a listener recording the stages of the given method into its own scene, if the method is targeted.
   */
  public static @Nullable DecompileStageListener methodListener(StructClass cl, StructMethod mt) {
    ClassSession session = SESSIONS.get(cl.qualifiedName);
    if (session == null) {
      return null;
    }

    Target target = session.target;
    boolean matches = target.methodName() == null
      // A whole class is targeted, with the classes nested in it
      ? session.targetClasses.contains(cl.qualifiedName)
      : target.matchesMethod(cl.qualifiedName, mt.getName(), mt.getDescriptor());
    if (!matches) {
      return null;
    }

    SceneRecorder scene = session.methodScene(cl, mt);
    return new DecompileStageListener() {
      @Override
      public void onStage(String name, String detail, DecompilePhase phase, @Nullable RootStatement root) {
        if (root != null) {
          scene.snapshot(SceneRecorder.Kind.STAGE, name, detail, phase, () -> DebugText.of(root, phase));
        }
      }

      @Override
      public void onPhase(DecompilePhase phase, @Nullable RootStatement root) {
        if (root != null) {
          scene.snapshot(SceneRecorder.Kind.PHASE, phase.displayName, "", phase, () -> DebugText.of(root, phase));
        }
      }

      @Override
      public void onText(String name, String detail, DecompilePhase phase, Supplier<DebugText> text) {
        scene.snapshot(SceneRecorder.Kind.STAGE, name, detail, phase, text);
      }

      @Override
      public void onText(String name, String detail, DecompilePhase phase, Supplier<DebugText> text, List<Mark> marks) {
        scene.snapshot(SceneRecorder.Kind.STAGE, name, detail, phase, text, null, marks);
      }

      @Override
      public void onTextSubstep(String name, DecompilePhase phase, Supplier<DebugText> text) {
        scene.snapshot(SceneRecorder.Kind.SUBSTEP, name, "", phase, text);
      }

      @Override
      public void onTextSubstep(String name, DecompilePhase phase, Supplier<DebugText> text, List<Mark> causes) {
        scene.snapshot(SceneRecorder.Kind.SUBSTEP, name, "", phase, text, null, causes);
      }

      @Override
      public void onSubstep(String name, DecompilePhase phase, RootStatement root, List<Mark> causes) {
        scene.snapshot(SceneRecorder.Kind.SUBSTEP, name, "", phase, () -> substepText(root, phase), null, causes);
      }

      @Override
      public void onSubstep(String name, DecompilePhase phase, RootStatement root) {
        scene.snapshot(SceneRecorder.Kind.SUBSTEP, name, "", phase, () -> substepText(root, phase));
      }

      @Override
      public void onSubstep(String name, DecompilePhase phase, RootStatement root, String memoryTitle, List<MemoryItem> memory) {
        scene.snapshot(SceneRecorder.Kind.SUBSTEP, name, "", phase, () -> substepText(root, phase),
          tree -> memoryText(tree, memoryTitle, memory, phase));
      }
    };
  }

  private static DebugText substepText(RootStatement root, DecompilePhase phase) {
    DebugText text = DebugText.of(root, phase);
    // SSA versions only exist temporarily within a stage (e.g. while stack variables are simplified), and would
    // otherwise appear and disappear all over the method between substeps
    text.removeInlays(InlayKind.SSA);
    return text;
  }

  /**
   * The debug text of the memory of a stage: one line per expression, labelled with where it is held. Expressions that
   * are (also) in the tree are left out, as they are already shown there.
   */
  private static DebugText memoryText(DebugText tree, String title, List<DecompileStageListener.MemoryItem> memory, DecompilePhase phase) {
    Set<String> treeKeys = new HashSet<>();
    Set<String> copied = new HashSet<>(); // nodes that were copied into something that is shown
    collectKeys(tree, treeKeys, copied);
    List<DebugText> exprs = new ArrayList<>();
    for (DecompileStageListener.MemoryItem item : memory) {
      DebugText expr = item.exprent() == null ? null : DebugText.of(item.exprent(), phase);
      exprs.add(expr);
      if (expr != null) {
        collectKeys(expr, new HashSet<>(), copied);
      }
    }
    List<DebugText> rows = new ArrayList<>();
    for (int i = 0; i < memory.size(); i++) {
      DecompileStageListener.MemoryItem item = memory.get(i);
      DebugText expr = exprs.get(i);
      if (expr == null || item.usedByCopy() && copied.contains(expr.key)) {
        // Used up: a copy of it is shown instead
        continue;
      }
      expr.removeInlays(InlayKind.SSA);
      Set<String> keys = new HashSet<>();
      collectKeys(expr, keys, new HashSet<>());
      if (!Collections.disjoint(keys, treeKeys)) {
        continue;
      }
      DebugText row = DebugText.forOther("mem/" + item.label(), DebugText.NodeKind.OTHER, "MemoryItem");
      row.inlay(InlayKind.ID, item.label());
      row.child(expr, 0);
      rows.add(row);
    }
    DebugText mem = DebugText.forOther("memory", DebugText.NodeKind.OTHER, title);
    mem.list(rows, "", "", true, 0);
    return mem;
  }

  private static void collectKeys(DebugText node, Set<String> out, Set<String> lineage) {
    out.add(node.key);
    lineage.addAll(node.lineage);
    for (DebugText child : node.children()) {
      collectKeys(child, out, lineage);
    }
  }

  /**
   * Records the {@code toJava} output of a method, if the method has a scene.
   */
  public static void methodJava(StructClass cl, StructMethod mt, TextBuffer code) {
    ClassSession session = SESSIONS.get(cl.qualifiedName);
    if (session == null) {
      return;
    }
    SceneRecorder scene;
    synchronized (session) {
      scene = session.methodScenes.get(cl.qualifiedName + "." + InterpreterUtil.makeUniqueKey(mt.getName(), mt.getDescriptor()));
    }
    if (scene != null) {
      setJava(scene, code);
    }
  }

  /**
   * Records the {@code toJava} output of a class, if it is the root of a recorded class tree whose class scene shows
   * the whole class.
   */
  public static void classJava(ClassNode root, TextBuffer code) {
    ClassSession session = SESSIONS.get(root.classStruct.qualifiedName);
    if (session != null && session.root == root && session.target.methodName() == null
        && session.target.className().equals(root.classStruct.qualifiedName)) {
      setJava(session.classScene, code);
    }
  }

  private static void setJava(SceneRecorder scene, TextBuffer code) {
    try {
      Object indent = DecompilerContext.getProperty(IFernflowerPreferences.INDENT_STRING);
      String text = code.convertToStringAndAllowDataDiscard().replace(DecompilerContext.getNewLineSeparator(), "\n");
      scene.setJavaText(JavaDiff.normalizeIndent(text, indent == null ? "   " : indent.toString()));
    } catch (CancelationManager.CanceledException e) {
      throw e;
    } catch (Throwable t) {
      warn("Manim export: failed to record the Java output of " + scene.sceneName, t);
    }
  }

  // *****************************************************************************
  // class stages
  // *****************************************************************************

  /**
   * Records a class level stage for the class tree containing the given class.
   */
  public static void classStage(ClassNode node, String name) {
    ClassSession session = SESSIONS.get(node.classStruct.qualifiedName);
    if (session != null) {
      String detail = node == session.root ? "" : DebugJava.simpleClassName(node.classStruct.qualifiedName);
      session.classStage(name, detail, DecompilePhase.CLASS_PROCESSING, false);
    }
  }

  /**
   * Returns a listener recording the late processing stages of a method into the class scene.
   */
  public static @Nullable DecompileStageListener classListener(ClassNode node, String methodName) {
    ClassSession session = SESSIONS.get(node.classStruct.qualifiedName);
    if (session == null) {
      return null;
    }
    return new DecompileStageListener() {
      @Override
      public void onStage(String name, String detail, DecompilePhase phase, @Nullable RootStatement root) {
        session.classStage(name, methodName, DecompilePhase.CLASS_PROCESSING, false);
      }

      @Override
      public void onPhase(DecompilePhase phase, @Nullable RootStatement root) {
      }
    };
  }

  private static void warn(String message, Throwable t) {
    if (DecompilerContext.getCurrentContext() != null) {
      DecompilerContext.getLogger().writeMessage(message, IFernflowerLogger.Severity.WARN, t);
    }
  }

  // *****************************************************************************
  // session
  // *****************************************************************************

  static final class ClassSession {
    final ClassNode root;
    final Target target;
    final File dir;
    final Map<String, SceneRecorder> methodScenes = new LinkedHashMap<>();
    final SceneRecorder classScene;
    /** The target class and the classes nested in it. */
    final Set<String> targetClasses = new HashSet<>();
    private DecompilePhase classPhase = null;

    ClassSession(ClassNode root, Target target, File dir) {
      this.root = root;
      this.target = target;
      this.dir = dir;
      ClassNode targetNode = findClass(root, target.className());
      if (targetNode != null) {
        List<String> names = new ArrayList<>();
        collectNames(targetNode, names);
        targetClasses.addAll(names);
      }
      String simple = sanitize(DebugJava.simpleClassName(target.className()));
      this.classScene = new SceneRecorder(simple + "_class", DebugJava.simpleClassName(target.className()));
    }

    synchronized SceneRecorder methodScene(StructClass cl, StructMethod mt) {
      String key = cl.qualifiedName + "." + InterpreterUtil.makeUniqueKey(mt.getName(), mt.getDescriptor());
      return methodScenes.computeIfAbsent(key, k -> {
        String base = sanitize(DebugJava.simpleClassName(cl.qualifiedName) + "_" + mt.getName());
        String name = base;
        int i = 1;
        Set<String> used = new HashSet<>();
        for (SceneRecorder rec : methodScenes.values()) {
          used.add(rec.sceneName);
        }
        used.add(classScene.sceneName);
        while (used.contains(name)) {
          name = base + "_" + (++i);
        }
        return new SceneRecorder(name, DebugJava.simpleClassName(cl.qualifiedName) + "." + mt.getName()
          // Without packages, like the class name
          + mt.getDescriptor().replaceAll("L(?:[^;/]+/)+", "L"));
      });
    }

    synchronized void classStage(String name, String detail, DecompilePhase phase, boolean force) {
      String onlyClass = target.className().equals(root.classStruct.qualifiedName) && target.methodName() == null ? null : target.className();
      String onlyMethod = target.methodKey();
      if (onlyMethod == null && target.methodName() != null) {
        onlyMethod = findMethodKey(root, target);
      }
      String fOnlyMethod = onlyMethod;

      if (classPhase != null && classPhase != phase && !classScene.isEmpty()) {
        classScene.snapshot(SceneRecorder.Kind.PHASE, phase.displayName, "", phase, () -> ClassDebugText.of(root, phase, onlyClass, fOnlyMethod));
      }
      classPhase = phase;
      classScene.snapshot(SceneRecorder.Kind.STAGE, name, detail, phase, () -> ClassDebugText.of(root, phase, onlyClass, fOnlyMethod));
    }

    private static @Nullable ClassNode findClass(ClassNode node, String name) {
      if (node.classStruct.qualifiedName.equals(name)) {
        return node;
      }
      for (ClassNode nested : node.nested) {
        ClassNode res = findClass(nested, name);
        if (res != null) {
          return res;
        }
      }
      return null;
    }

    private static @Nullable String findMethodKey(ClassNode node, Target target) {
      if (node.classStruct.qualifiedName.equals(target.className())) {
        for (StructMethod mt : node.classStruct.getMethods()) {
          if (mt.getName().equals(target.methodName())) {
            return InterpreterUtil.makeUniqueKey(mt.getName(), mt.getDescriptor());
          }
        }
      }
      for (ClassNode nested : node.nested) {
        String res = findMethodKey(nested, target);
        if (res != null) {
          return res;
        }
      }
      return null;
    }

    synchronized void write() throws Exception {
      List<SceneRecorder> scenes = new ArrayList<>();
      for (SceneRecorder scene : methodScenes.values()) {
        if (!scene.isEmpty()) {
          scenes.add(scene);
        }
      }
      if (!classScene.isEmpty()) {
        scenes.add(classScene);
      }
      if (scenes.isEmpty()) {
        return;
      }

      if (!dir.isDirectory() && !dir.mkdirs()) {
        throw new IllegalStateException("Could not create directory " + dir);
      }
      File file = new File(dir, sanitize(DebugJava.simpleClassName(root.classStruct.qualifiedName)) + ".py");
      ManimWriter.write(file, root.classStruct.qualifiedName, scenes);
    }
  }

  static String sanitize(String name) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      sb.append(Character.isLetterOrDigit(c) && c < 128 ? c : '_');
    }
    if (sb.isEmpty() || Character.isDigit(sb.charAt(0))) {
      sb.insert(0, '_');
    }
    return sb.toString();
  }
}
