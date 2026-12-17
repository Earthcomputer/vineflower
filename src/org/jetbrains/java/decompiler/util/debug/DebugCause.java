package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.java.decompiler.code.Instruction;
import org.jetbrains.java.decompiler.code.cfg.BasicBlock;
import org.jetbrains.java.decompiler.code.cfg.ControlFlowGraph;
import org.jetbrains.java.decompiler.code.cfg.ExceptionRangeCFG;
import org.jetbrains.java.decompiler.modules.decompiler.StatEdge;
import org.jetbrains.java.decompiler.modules.decompiler.exps.Exprent;
import org.jetbrains.java.decompiler.modules.decompiler.stats.BasicBlockStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.CatchAllStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.CatchStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.DoStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.IfStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.SequenceStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.Statement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.SwitchStatement;
import org.jetbrains.java.decompiler.modules.decompiler.stats.SynchronizedStatement;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Builds the causes of a transformation (see {@link DecompileStageListener#onSubstep(String, DecompilePhase,
 * org.jetbrains.java.decompiler.modules.decompiler.stats.RootStatement, List)}): the nodes and edges a transformation
 * was based on, pointed out right before it is shown, so that it is clear why it was done.
 * <p>
 * Causes are keys of the debug text. A key may also select a single inlay hint of a node, as {@code key⟨text⟩} (edges
 * are inlay hints during structuring and on the control flow graph).
 */
public final class DebugCause {
  public static final String KIND = "cause";

  private DebugCause() {
  }

  public static DecompileStageListener.Mark mark(String label, Collection<String> keys) {
    return new DecompileStageListener.Mark(label, KIND, new ArrayList<>(new LinkedHashSet<>(keys)));
  }

  public static List<DecompileStageListener.Mark> marks(String label, Collection<String> keys) {
    return keys.isEmpty() ? List.of() : List.of(mark(label, keys));
  }

  public static String statKey(Statement stat) {
    return DebugText.statKey(stat.id);
  }

  /** A single inlay hint of a node. */
  public static String inlay(String key, String text) {
    return key + "⟨" + text + "⟩";
  }

  // -------------------------------------------------------------------------------------------------------------------
  // statements (structuring)
  // -------------------------------------------------------------------------------------------------------------------

  /** The header line of a statement: its opening text and its id. */
  public static List<String> header(Statement stat) {
    String key = DebugText.statKey(stat.id);
    if (stat instanceof BasicBlockStatement block) {
      return List.of(DebugText.forOther("b" + block.getBlock().id + "/open", DebugText.NodeKind.OTHER, "").key, inlay(key, "#" + stat.id));
    }
    return List.of(inlay(key, "#" + stat.id));
  }

  /** An edge between statements, as shown on its source. */
  public static String edge(StatEdge edge) {
    String key = DebugText.statKey(edge.getSource().id);
    String target = "#" + edge.getDestination().id;
    return inlay(key, edge.getType() == StatEdge.TYPE_EXCEPTION ? "exc→" + target : "→" + target);
  }

  /** The regular edges leaving a statement, as shown on it. */
  public static List<String> regularEdges(Statement stat) {
    List<String> keys = new ArrayList<>();
    for (StatEdge edge : stat.getSuccessorEdges(StatEdge.TYPE_REGULAR)) {
      keys.add(edge(edge));
    }
    return keys;
  }

  /** An expression, with all of its subexpressions. */
  public static List<String> exprent(Exprent expr) {
    List<String> keys = new ArrayList<>();
    for (Exprent e : expr.getAllExprents(true, true)) {
      keys.add(DebugText.exprKey(e.id));
    }
    return keys;
  }

  /** The last instruction of a statement that ends with a basic block (e.g. the conditional jump of an if). */
  public static List<String> lastInstruction(Statement stat) {
    while (!(stat instanceof BasicBlockStatement) && !stat.getStats().isEmpty()) {
      stat = stat.getStats().getLast();
    }
    if (stat instanceof BasicBlockStatement block && block.getBlock().size() > 0) {
      return List.of(instruction(block.getBlock().getLastInstruction()));
    }
    return List.of();
  }

  public static String instruction(Instruction instr) {
    return DebugText.forOther("i" + instr.startOffset, DebugText.NodeKind.OTHER, "").key;
  }

  /**
   * What statement building recognized when it finds a statement, before the statement replaces its parts: e.g. the
   * conditional jump and the two edges leaving the head of an if, or the exception edges into a catch handler.
   */
  public static List<DecompileStageListener.Mark> found(Statement result) {
    return found(result, regularEdges(result.getStats().isEmpty() ? result : result.getStats().get(0)));
  }

  /**
   * Like {@link #found(Statement)}, with the regular edges that left the head of the statement before it was built
   * ({@link #regularEdges}): building an if takes the edge to the code after it away from its head.
   */
  public static List<DecompileStageListener.Mark> found(Statement result, List<String> headEdges) {
    Set<String> keys = new LinkedHashSet<>();
    List<Statement> stats = result.getStats();
    if (stats.isEmpty()) {
      return List.of();
    }
    Statement head = stats.get(0);
    String label;
    if (result instanceof IfStatement) {
      label = "A block ending in a conditional jump, with two successors";
      keys.addAll(lastInstruction(head));
      keys.addAll(headEdges);
    } else if (result instanceof SwitchStatement) {
      label = "A block ending in a switch, and the targets of its cases";
      keys.addAll(lastInstruction(head));
      keys.addAll(headEdges);
    } else if (result instanceof SequenceStatement) {
      label = "Statements that always run one after the other";
      for (int i = 0; i + 1 < stats.size(); i++) {
        for (StatEdge edge : stats.get(i).getSuccessorEdges(StatEdge.TYPE_REGULAR)) {
          if (edge.getDestination() == stats.get(i + 1)) {
            keys.add(edge(edge));
          }
        }
      }
    } else if (result instanceof DoStatement) {
      label = "An edge back to the start of the statement: a loop";
      for (StatEdge edge : head.getPredecessorEdges(Statement.STATEDGE_DIRECT_ALL)) {
        if (edge.getSource() == head || head.containsStatementStrict(edge.getSource())) {
          keys.add(edge(edge));
        }
      }
    } else if (result instanceof CatchStatement) {
      label = "Exception edges from the protected statement to its handlers";
      for (StatEdge edge : head.getSuccessorEdges(StatEdge.TYPE_EXCEPTION)) {
        if (stats.contains(edge.getDestination())) {
          keys.add(edge(edge));
          keys.addAll(header(edge.getDestination()));
        }
      }
    } else if (result instanceof CatchAllStatement) {
      label = "An exception edge to a handler that catches everything (a finally, or a monitor exit)";
      for (StatEdge edge : head.getSuccessorEdges(StatEdge.TYPE_EXCEPTION)) {
        if (stats.contains(edge.getDestination())) {
          keys.add(edge(edge));
          keys.addAll(header(edge.getDestination()));
        }
      }
    } else if (result instanceof SynchronizedStatement) {
      label = "A monitorenter, and the handler that releases the monitor";
      keys.add(inlay(DebugText.statKey(head.id), "monitorenter"));
    } else {
      return List.of();
    }
    return marks(label, keys);
  }

  // -------------------------------------------------------------------------------------------------------------------
  // control flow graph
  // -------------------------------------------------------------------------------------------------------------------

  public static String blockKey(BasicBlock block) {
    return DebugText.forOther("b" + block.id, DebugText.NodeKind.OTHER, "").key;
  }

  /** The opening text of a basic block ("block {"), in the control flow graph and during structuring. */
  public static String blockOpen(BasicBlock block) {
    return DebugText.forOther("b" + block.id + "/open", DebugText.NodeKind.OTHER, "").key;
  }

  /** The header line of a basic block: its opening text and its name. */
  public static List<String> header(ControlFlowGraph graph, BasicBlock block) {
    return List.of(DebugText.forOther("b" + block.id + "/open", DebugText.NodeKind.OTHER, "").key,
      inlay(blockKey(block), CfgDebugText.name(graph, block)));
  }

  /** A regular edge of the control flow graph, as shown on its source. */
  public static String edge(ControlFlowGraph graph, BasicBlock from, BasicBlock to) {
    return inlay(blockKey(from), "→" + CfgDebugText.name(graph, to));
  }

  /** The line of an exception range of the control flow graph. */
  public static String range(ExceptionRangeCFG range) {
    return DebugText.forOther(CfgDebugText.rangeKey(range), DebugText.NodeKind.OTHER, "").key;
  }

  /** A block, and the edges that lead into it (exception edges too). */
  public static List<String> blockAndEdgesInto(ControlFlowGraph graph, BasicBlock block) {
    List<String> keys = new ArrayList<>(header(graph, block));
    for (BasicBlock pred : block.getPreds()) {
      keys.add(edge(graph, pred, block));
    }
    for (BasicBlock pred : block.getPredExceptions()) {
      keys.add(exceptionEdge(graph, pred, block));
    }
    return keys;
  }

  /** An exception edge of the control flow graph, as shown on its source. */
  public static String exceptionEdge(ControlFlowGraph graph, BasicBlock from, BasicBlock handler) {
    return inlay(blockKey(from), "exc→" + CfgDebugText.name(graph, handler));
  }
}
