package org.jetbrains.java.decompiler.main.rels;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.code.Instruction;
import org.jetbrains.java.decompiler.code.cfg.ControlFlowGraph;
import org.jetbrains.java.decompiler.modules.decompiler.ValidationHelper;
import org.jetbrains.java.decompiler.modules.decompiler.stats.RootStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.Statement;
import org.jetbrains.java.decompiler.struct.StructMethod;
import org.jetbrains.java.decompiler.util.DotExporter;
import org.jetbrains.java.decompiler.util.debug.CfgDebugText;
import org.jetbrains.java.decompiler.util.debug.DebugCause;
import org.jetbrains.java.decompiler.util.debug.DecompilePhase;
import org.jetbrains.java.decompiler.util.debug.DecompileStageListener;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

public final class DecompileRecord {
  private final List<String> names = new ArrayList<>();
  private final StructMethod mt;
  private int mainLoopIteration = 0;
  private int mergeLoopIteration = 0;
  private DecompilePhase phase = DecompilePhase.STRUCTURING;
  private @Nullable DecompileStageListener listener = null;

  public DecompileRecord(StructMethod mt) {
    this.mt = mt;
  }

  public DecompileRecord(StructMethod mt, DecompilePhase phase) {
    this.mt = mt;
    this.phase = phase;
  }

  /**
   * Sets a listener that is notified of every stage, including stages that didn't change anything.
   */
  public void setListener(@Nullable DecompileStageListener listener) {
    this.listener = listener;
  }

  public @Nullable DecompileStageListener getListener() {
    return listener;
  }

  public DecompilePhase getPhase() {
    return phase;
  }

  /**
   * Changes the current decompilation phase, which determines what debug output shows.
   */
  public void setPhase(DecompilePhase phase, @Nullable RootStatement root) {
    if (this.phase != phase) {
      this.phase = phase;
      if (listener != null) {
        listener.onPhase(phase, root);
      }
    }
  }

  /**
   * Records a stage that was attempted. If it changed the code, it is added to the record like {@link #add(String, RootStatement)},
   * otherwise only the listener is notified.
   *
   * @return {@code changed}
   */
  public boolean record(String name, @Nullable RootStatement root, boolean changed) {
    if (changed) {
      add(name, root);
    } else if (listener != null) {
      listener.onStage(name, loopDetail(), phase, root);
    }
    return changed;
  }

  /**
   * Notifies the listener of a stage working on the bytecode of the method, before the control flow graph exists.
   *
   * @param raw whether to show instructions as encoded in the class file, before opcode normalization
   */
  public void bytecode(String name, Iterable<Instruction> seq, boolean raw) {
    if (listener != null) {
      listener.onText(name, loopDetail(), phase, () -> CfgDebugText.bytecode(seq, raw));
    }
  }

  /**
   * Notifies the listener of a stage working on the control flow graph, before statements exist.
   */
  public void graph(String name, ControlFlowGraph graph) {
    if (listener != null) {
      listener.onText(name, loopDetail(), phase, () -> CfgDebugText.graph(graph));
    }
  }

  /**
   * Like {@link #graph(String, ControlFlowGraph)}, pointing out nodes of the previous state first.
   *
   * @param marks produces the nodes to point out (only called when the method is recorded)
   */
  public void graph(String name, ControlFlowGraph graph, Supplier<List<DecompileStageListener.Mark>> marks) {
    if (listener != null) {
      listener.onText(name, loopDetail(), phase, () -> CfgDebugText.graph(graph), marks.get());
    }
  }

  /**
   * Notifies the listener of an intermediate state of the control flow graph within the current stage, so that it can
   * be shown one transformation at a time.
   *
   * @param name a short description of the transformation that was just done
   */
  public void graphSubstep(String name, ControlFlowGraph graph) {
    if (listener != null) {
      listener.onTextSubstep(name, phase, () -> CfgDebugText.graph(graph));
    }
  }

  /**
   * Like {@link #graphSubstep(String, ControlFlowGraph)}, with what the transformation was based on, pointed out in the
   * previous state before the transformation is shown (see {@link DebugCause}).
   */
  public void graphSubstep(String name, ControlFlowGraph graph, List<DecompileStageListener.Mark> causes) {
    if (listener != null) {
      listener.onTextSubstep(name, phase, () -> CfgDebugText.graph(graph), causes);
    }
  }

  /**
   * Notifies the listener of the record of the method being decompiled on this thread of an intermediate state within
   * the current stage, if the method is being recorded. Lets stages that do many independent transformations be shown
   * one transformation at a time. Does nothing (beyond a thread local lookup) when nothing is recorded.
   *
   * @param mt   the method being transformed, to ignore calls for other methods (e.g. from class level processing)
   * @param stat any statement of the tree being transformed
   * @param name a short description of the transformation that was just done
   */
  public static void substep(StructMethod mt, Statement stat, String name) {
    substep(mt, stat, name, null, null);
  }

  /**
   * Like {@link #substep(StructMethod, Statement, String)}, also showing expressions the stage holds outside of the
   * statement tree.
   *
   * @param memoryTitle a name for the memory, such as "stack"
   * @param memory      produces the expressions held (only called when the method is recorded)
   */
  public static void substep(StructMethod mt, Statement stat, String name, @Nullable String memoryTitle,
                             @Nullable Supplier<List<DecompileStageListener.MemoryItem>> memory) {
    if (!isRecording(mt) || stat == null) {
      return;
    }
    DecompileRecord record = MethodProcessor.debugCurrentDecompileRecord.get();
    Statement root = stat;
    while (root.getParent() != null) {
      root = root.getParent();
    }
    if (root instanceof RootStatement rootStat) {
      if (memory == null) {
        record.listener.onSubstep(name, record.phase, rootStat);
      } else {
        record.listener.onSubstep(name, record.phase, rootStat, memoryTitle, memory.get());
      }
    }
  }

  /**
   * Like {@link #substep(StructMethod, Statement, String)}, with what the transformation was based on: nodes and edges
   * of the state before it, pointed out right before it is shown (see {@link DebugCause}). The causes must be computed
   * before the transformation (when {@link #isRecording} is true), as the edges they point at may be gone after it.
   */
  public static void substep(StructMethod mt, Statement stat, String name, List<DecompileStageListener.Mark> causes) {
    if (!isRecording(mt) || stat == null) {
      return;
    }
    DecompileRecord record = MethodProcessor.debugCurrentDecompileRecord.get();
    Statement root = stat;
    while (root.getParent() != null) {
      root = root.getParent();
    }
    if (root instanceof RootStatement rootStat) {
      record.listener.onSubstep(name, record.phase, rootStat, causes);
    }
  }

  /**
   * Like {@link #substep(StructMethod, Statement, String, List)}, for the method the statement belongs to (for passes
   * that don't know their method).
   */
  public static void substep(Statement stat, String name, List<DecompileStageListener.Mark> causes) {
    StructMethod mt = methodOf(stat);
    if (mt != null) {
      substep(mt, stat, name, causes);
    }
  }

  /**
   * Whether substeps of the method the statement belongs to are recorded on this thread.
   */
  public static boolean isRecording(Statement stat) {
    StructMethod mt = methodOf(stat);
    return mt != null && isRecording(mt);
  }

  private static @Nullable StructMethod methodOf(Statement stat) {
    while (stat.getParent() != null) {
      stat = stat.getParent();
    }
    return stat instanceof RootStatement root ? root.mt : null;
  }

  /**
   * Whether substeps of the given method are recorded on this thread, to skip work that is only needed for them.
   */
  public static boolean isRecording(StructMethod mt) {
    DecompileRecord record = MethodProcessor.debugCurrentDecompileRecord.get();
    return record != null && record.listener != null && record.mt == mt;
  }

  private String loopDetail() {
    StringBuilder sb = new StringBuilder();
    if (this.mainLoopIteration > 0) {
      sb.append("main loop ").append(this.mainLoopIteration);
    }
    if (this.mergeLoopIteration > 0) {
      sb.append(sb.length() > 0 ? ", " : "").append("merge loop ").append(this.mergeLoopIteration);
    }
    return sb.toString();
  }

  public void add(String name, @Nullable RootStatement root) {
    if (listener != null) {
      listener.onStage(name, loopDetail(), phase, root);
    }

    String exportName = "";
    if (this.mainLoopIteration > 0) {
      exportName += "Loop_" + this.mainLoopIteration + "_";
    }

    if (this.mergeLoopIteration > 0) {
      exportName += "Merge_" + this.mergeLoopIteration + "_";
    }

    exportName += name;

    add(exportName);

    if (root == null) {
      return;
    }

    DotExporter.toDotFile(root, mt, "debug", exportName);

    // Ensure that code at the end of this stage is valid
    ValidationHelper.validateStatement(root);
  }

  public void add(String name) {
    this.names.add(name);
  }

  public void incrementMainLoop() {
    this.mainLoopIteration++;
  }

  public void incrementMergeLoop() {
    this.mergeLoopIteration++;
  }

  public void resetMainLoop() {
    this.mainLoopIteration = 0;
  }

  public void resetMergeLoop() {
    this.mergeLoopIteration = 0;
  }

  public List<String> getNames() {
    return names;
  }

  public void print() {
    for (int i = 0; i < this.names.size(); i++) {
      System.out.println(i + " " + this.names.get(i));
    }
  }
}
