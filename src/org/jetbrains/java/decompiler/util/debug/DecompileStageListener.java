package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.modules.decompiler.exps.Exprent;
import org.jetbrains.java.decompiler.modules.decompiler.stats.RootStatement;

import java.util.List;
import java.util.function.Supplier;

/**
 * Receives notifications about decompilation stages from a {@link org.jetbrains.java.decompiler.main.rels.DecompileRecord}.
 */
public interface DecompileStageListener {
  /**
   * Called after a decompilation stage ran (whether or not it changed anything).
   *
   * @param name   the name of the stage
   * @param detail extra information, such as the main/merge loop iteration (may be empty)
   * @param phase  the current decompilation phase
   * @param root   the statement tree after the stage, if available
   */
  void onStage(String name, String detail, DecompilePhase phase, @Nullable RootStatement root);

  /**
   * Called when the decompilation phase changes.
   */
  void onPhase(DecompilePhase phase, @Nullable RootStatement root);

  /**
   * Called after a stage that works on something other than a statement tree (such as the bytecode or the control flow
   * graph, before statements exist).
   *
   * @param text produces the debug text of the state after the stage
   */
  default void onText(String name, String detail, DecompilePhase phase, Supplier<DebugText> text) {
  }

  /**
   * Nodes of the state before a stage to point out before animating the stage, e.g. the instructions that end a basic
   * block before the control flow graph is built.
   *
   * @param label what the nodes are, shown while they are highlighted
   * @param kind  how they are highlighted (the runtime picks a color for each kind)
   * @param keys  the keys of the nodes. A key may select a single inlay hint of a node instead, as
   *              {@code key⟨inlay text⟩} (see {@link DebugCause})
   */
  record Mark(String label, String kind, List<String> keys) {
  }

  /**
   * Like {@link #onText(String, String, DecompilePhase, Supplier)}, with nodes of the previous state to point out
   * first.
   */
  default void onText(String name, String detail, DecompilePhase phase, Supplier<DebugText> text, List<Mark> marks) {
    onText(name, detail, phase, text);
  }

  /**
   * Called for an intermediate state within a stage, so that a stage doing many independent transformations can be
   * shown one transformation at a time. The substeps belong to the next stage reported with {@link #onStage}.
   *
   * @param name a short description of the transformation that was just done
   */
  default void onSubstep(String name, DecompilePhase phase, RootStatement root) {
  }

  /**
   * An expression a stage holds on to outside of the statement tree (for example on a stack, or in a map of values
   * waiting to be inlined), shown next to the code.
   *
   * @param label      a short name for where it is held, such as a stack slot or a variable name
   * @param usedByCopy whether the item is used up once a copy of it is shown (it is then no longer shown itself)
   */
  record MemoryItem(String label, Exprent exprent, boolean usedByCopy) {
    public MemoryItem(String label, Exprent exprent) {
      this(label, exprent, false);
    }
  }

  /**
   * Like {@link #onSubstep(String, DecompilePhase, RootStatement)}, with what the stage holds in memory at that point.
   *
   * @param memoryTitle a name for the memory, such as "stack"
   * @param memory      the expressions held, in display order
   */
  default void onSubstep(String name, DecompilePhase phase, RootStatement root, String memoryTitle, List<MemoryItem> memory) {
    onSubstep(name, phase, root);
  }

  /**
   * Like {@link #onSubstep(String, DecompilePhase, RootStatement)}, for stages before statements exist (such as stages
   * working on the control flow graph), with their own text.
   */
  default void onTextSubstep(String name, DecompilePhase phase, Supplier<DebugText> text) {
  }

  /**
   * Like {@link #onSubstep(String, DecompilePhase, RootStatement)}, with what the transformation was based on: nodes
   * (and edges) of the previous state that are pointed out right before the transformation is shown.
   */
  default void onSubstep(String name, DecompilePhase phase, RootStatement root, List<Mark> causes) {
    onSubstep(name, phase, root);
  }

  /**
   * Like {@link #onTextSubstep(String, DecompilePhase, Supplier)}, with what the transformation was based on (see
   * {@link #onSubstep(String, DecompilePhase, RootStatement, List)}).
   */
  default void onTextSubstep(String name, DecompilePhase phase, Supplier<DebugText> text, List<Mark> causes) {
    onTextSubstep(name, phase, text);
  }
}
