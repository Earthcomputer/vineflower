package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.main.decompiler.CancelationManager;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Records snapshots of debug text for one animated scene (a method, or a whole class).
 */
public final class SceneRecorder {
  public enum Kind {
    /** A decompilation stage. */
    STAGE,
    /** A change of decompilation phase, which changes which data is displayed but not the structure. */
    PHASE,
    /** An intermediate state within the next stage. */
    SUBSTEP
  }

  /**
   * @param memory what the stage holds outside of the tree (see {@link DecompileStageListener.MemoryItem}), or null
   */
  public record Snapshot(Kind kind, String name, String detail, DecompilePhase phase, DebugText text, @Nullable DebugText memory,
                         List<DecompileStageListener.Mark> marks) {
  }

  public final String sceneName;
  public final String title;
  private final List<Snapshot> snapshots = new ArrayList<>();
  private boolean failed = false;
  private String javaText = null;

  public SceneRecorder(String sceneName, String title) {
    this.sceneName = sceneName;
    this.title = title;
  }

  public synchronized void snapshot(Kind kind, String name, String detail, DecompilePhase phase, Supplier<DebugText> text) {
    snapshot(kind, name, detail, phase, text, null);
  }

  /**
   * @param memory produces the memory shown next to the tree, given the tree (may be null)
   */
  public synchronized void snapshot(Kind kind, String name, String detail, DecompilePhase phase, Supplier<DebugText> text,
                                    @Nullable Function<DebugText, DebugText> memory) {
    snapshot(kind, name, detail, phase, text, memory, List.of());
  }

  /**
   * @param marks nodes of the previous snapshot to point out before animating this one
   */
  public synchronized void snapshot(Kind kind, String name, String detail, DecompilePhase phase, Supplier<DebugText> text,
                                    @Nullable Function<DebugText, DebugText> memory, List<DecompileStageListener.Mark> marks) {
    if (failed) {
      return;
    }

    try {
      DebugText root = text.get();
      if (root == null) {
        return;
      }
      root.makeKeysUnique();
      DebugText mem = memory == null ? null : memory.apply(root);
      if (mem != null) {
        mem.makeKeysUnique();
      }
      snapshots.add(new Snapshot(kind, name, detail, phase, root, mem, marks));
    } catch (CancelationManager.CanceledException e) {
      throw e;
    } catch (Throwable t) {
      // Recording must never break decompilation
      failed = true;
      DecompilerContext.getLogger().writeMessage("Manim export: failed to record " + sceneName + " at stage " + name, IFernflowerLogger.Severity.WARN, t);
    }
  }

  /**
   * Sets the {@code toJava} output of the scene, shown as the last stage. Lines must be separated by {@code \n} and
   * indented with {@link DebugText#INDENT}.
   */
  public synchronized void setJavaText(String javaText) {
    this.javaText = javaText;
  }

  public synchronized String getJavaText() {
    return javaText;
  }

  public synchronized List<Snapshot> getSnapshots() {
    return Collections.unmodifiableList(new ArrayList<>(snapshots));
  }

  public synchronized boolean isEmpty() {
    return snapshots.isEmpty();
  }
}
