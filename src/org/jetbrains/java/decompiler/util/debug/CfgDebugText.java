package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.java.decompiler.code.CodeConstants;
import org.jetbrains.java.decompiler.code.ExceptionHandler;
import org.jetbrains.java.decompiler.code.FullInstructionSequence;
import org.jetbrains.java.decompiler.code.Instruction;
import org.jetbrains.java.decompiler.code.JumpInstruction;
import org.jetbrains.java.decompiler.code.SwitchInstruction;
import org.jetbrains.java.decompiler.code.cfg.BasicBlock;
import org.jetbrains.java.decompiler.code.cfg.ControlFlowGraph;
import org.jetbrains.java.decompiler.code.cfg.ExceptionRangeCFG;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Debug texts of a method before statements exist: its bytecode, and its control flow graph.
 * <p>
 * Instructions are keyed by their bytecode offset, and the braces of basic blocks by the block id, the same as in the
 * debug text of {@link org.jetbrains.java.decompiler.modules.decompiler.stats.BasicBlockStatement} before expressions
 * are built. This lets the animation follow instructions from the bytecode into the control flow graph, and from there
 * into statements.
 */
public final class CfgDebugText {
  private CfgDebugText() {
  }

  /**
   * The instructions of a method, in order.
   *
   * @param raw whether to show instructions as encoded in the class file, before opcode normalization
   */
  public static DebugText bytecode(Iterable<Instruction> seq, boolean raw) {
    DebugText root = DebugText.forOther("code", DebugText.NodeKind.OTHER, "Bytecode");
    root.text("code {").nl();
    root.list(DebugJava.instructionNodes(seq, raw), "", "", true, 1);
    root.text("}").nl();
    return root;
  }

  /**
   * The instructions that split the bytecode into basic blocks, as found by {@code ControlFlowGraph}: the jumps,
   * switches, returns and throws that end a block, then the jump targets and exception range boundaries that start one.
   */
  public static List<DecompileStageListener.Mark> blockBoundaries(FullInstructionSequence seq) {
    Set<String> ends = new LinkedHashSet<>();
    Set<String> starts = new LinkedHashSet<>();
    for (int i = 0; i < seq.length(); i++) {
      Instruction instr = seq.getInstr(i);
      switch (instr.group) {
        case CodeConstants.GROUP_JUMP -> {
          ends.add(key(instr));
          starts.add(key(seq.getInstr(((JumpInstruction) instr).destination)));
        }
        case CodeConstants.GROUP_SWITCH -> {
          ends.add(key(instr));
          SwitchInstruction sw = (SwitchInstruction) instr;
          for (int dest : sw.getDestinations()) {
            starts.add(key(seq.getInstr(dest)));
          }
          starts.add(key(seq.getInstr(sw.getDefaultDestination())));
        }
        case CodeConstants.GROUP_RETURN -> ends.add(key(instr));
        default -> {
        }
      }
    }
    for (ExceptionHandler handler : seq.exceptionTable().getHandlers()) {
      starts.add(key(seq.getInstr(handler.from())));
      starts.add(key(seq.getInstr(handler.handler())));
      if (handler.to() < seq.length()) {
        starts.add(key(seq.getInstr(handler.to())));
      }
    }
    List<DecompileStageListener.Mark> marks = new ArrayList<>();
    if (!ends.isEmpty()) {
      marks.add(new DecompileStageListener.Mark("Jumps, switches, returns and throws end a block", "end", new ArrayList<>(ends)));
    }
    if (!starts.isEmpty()) {
      marks.add(new DecompileStageListener.Mark("Their targets and try/catch boundaries start a block", "start", new ArrayList<>(starts)));
    }
    return marks;
  }

  /**
   * The instructions that leave the method (returns and throws), pointed out before they are linked to the exit block.
   */
  public static List<DecompileStageListener.Mark> exits(ControlFlowGraph graph) {
    List<String> keys = new ArrayList<>();
    for (BasicBlock block : graph.getBlocks()) {
      if (block.size() > 0) {
        Instruction last = block.getLastInstruction();
        if (last.group == CodeConstants.GROUP_RETURN || last.opcode == CodeConstants.opc_athrow) {
          keys.add(key(last));
        }
      }
    }
    return keys.isEmpty() ? List.of() : List.of(new DecompileStageListener.Mark("Returns and throws leave the method", DebugCause.KIND, keys));
  }

  private static String key(Instruction instr) {
    // Must match DebugJava.instructionNode
    return DebugText.forOther("i" + instr.startOffset, DebugText.NodeKind.OTHER, "").key;
  }

  /**
   * The basic blocks of a control flow graph with their instructions, successors and exception handlers.
   */
  public static DebugText graph(ControlFlowGraph graph) {
    DebugText root = DebugText.forOther("code", DebugText.NodeKind.OTHER, "ControlFlowGraph");
    root.text("code {").nl();

    List<DebugText> blocks = new ArrayList<>();
    for (BasicBlock block : graph.getBlocks()) {
      blocks.add(block(graph, block));
    }
    // The exit block isn't one of the blocks: it is shown once edges lead to it, as the target of their arrows
    BasicBlock exit = graph.getLast();
    if (exit != null && !graph.getBlocks().contains(exit) && (!exit.getPreds().isEmpty() || !exit.getPredExceptions().isEmpty())) {
      DebugText node = DebugText.forOther("b" + exit.id, DebugText.NodeKind.OTHER, "BasicBlock");
      node.text("<exit>");
      node.inlay(InlayKind.ID, name(graph, exit));
      node.nl();
      blocks.add(node);
    }
    root.list(blocks, "", "", false, 1);

    List<DebugText> ranges = new ArrayList<>();
    for (ExceptionRangeCFG range : graph.getExceptions()) {
      ranges.add(range(graph, range));
    }
    // Duplicate range keys (same handler and first protected block) are made unique when recorded
    root.list(ranges, "", "", true, 1);

    root.text("}").nl();
    return root;
  }

  private static DebugText block(ControlFlowGraph graph, BasicBlock block) {
    DebugText node = DebugText.forOther("b" + block.id, DebugText.NodeKind.OTHER, "BasicBlock");
    DebugJava.blockOpen(node, block);
    node.inlay(InlayKind.ID, name(graph, block));
    node.inlayIf(block == graph.getFirst(), InlayKind.FLAG, "first");
    node.nl();
    node.list(DebugJava.instructionNodes(block.getSeq(), false), "", "", true, 1);
    DebugJava.blockClose(node, block);

    for (BasicBlock succ : block.getSuccs()) {
      node.inlay(InlayKind.FLOW, "→" + name(graph, succ));
    }
    for (BasicBlock handler : block.getSuccExceptions()) {
      node.inlay(InlayKind.FLOW, "exc→" + name(graph, handler));
    }
    node.inlayIf(graph.getFinallyExits().contains(block), InlayKind.FLAG, "finallyExit");
    node.nl();
    return node;
  }

  static String rangeKey(ExceptionRangeCFG range) {
    List<BasicBlock> protectedRange = range.getProtectedRange();
    return "x" + range.getHandler().id + "_" + (protectedRange.isEmpty() ? "none" : String.valueOf(protectedRange.get(0).id));
  }

  private static DebugText range(ControlFlowGraph graph, ExceptionRangeCFG range) {
    List<BasicBlock> protectedRange = range.getProtectedRange();
    DebugText node = DebugText.forOther(rangeKey(range), DebugText.NodeKind.OTHER, "ExceptionRange");
    node.text("try");
    for (BasicBlock block : protectedRange) {
      node.text(" " + name(graph, block));
    }
    node.text(" catch ");
    List<String> types = range.getExceptionTypes();
    if (types == null || types.isEmpty()) {
      node.text("*");
    } else {
      for (int i = 0; i < types.size(); i++) {
        node.text((i > 0 ? " | " : "") + (types.get(i) == null ? "*" : DebugJava.simpleClassName(types.get(i))));
      }
    }
    node.text(" → " + name(graph, range.getHandler()));
    node.inlayIf(range.isCircular(), InlayKind.FLAG, "circular");
    return node;
  }

  static String name(ControlFlowGraph graph, BasicBlock block) {
    if (block == graph.getLast()) {
      return "exit";
    }
    return "B" + block.id;
  }
}
