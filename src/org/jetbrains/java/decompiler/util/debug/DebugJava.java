package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.code.CodeConstants;
import org.jetbrains.java.decompiler.code.Instruction;
import org.jetbrains.java.decompiler.code.InstructionSequence;
import org.jetbrains.java.decompiler.code.JumpInstruction;
import org.jetbrains.java.decompiler.code.SwitchInstruction;
import org.jetbrains.java.decompiler.code.cfg.BasicBlock;
import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.modules.decompiler.StatEdge;
import org.jetbrains.java.decompiler.modules.decompiler.stats.Statement;
import org.jetbrains.java.decompiler.struct.StructClass;
import org.jetbrains.java.decompiler.struct.consts.ConstantPool;
import org.jetbrains.java.decompiler.struct.consts.LinkConstant;
import org.jetbrains.java.decompiler.struct.consts.PooledConstant;
import org.jetbrains.java.decompiler.struct.consts.PrimitiveConstant;
import org.jetbrains.java.decompiler.struct.gen.CodeType;
import org.jetbrains.java.decompiler.struct.gen.VarType;
import org.jetbrains.java.decompiler.struct.gen.generics.GenericType;
import org.jetbrains.java.decompiler.util.TextUtil;

import java.util.*;

/**
 * Shared helpers for {@code toDebugJava} implementations. None of these have side effects on decompiler state.
 */
public final class DebugJava {
  private DebugJava() {
  }

  // *****************************************************************************
  // names
  // *****************************************************************************

  /**
   * Returns a type name without registering imports. Object types use their simple (unqualified) name, primitive and
   * internal types (such as {@code bytechar}) use their lowercase code type name.
   */
  public static String typeName(@Nullable VarType type) {
    if (type == null) {
      return "<nulltype>";
    }

    StringBuilder sb = new StringBuilder();
    switch (type.type) {
      case OBJECT -> sb.append(simpleClassName(type.value));
      case GENVAR -> sb.append(type.value);
      default -> sb.append(type.type.name().toLowerCase(Locale.ROOT));
    }

    if (type instanceof GenericType generic) {
      List<VarType> args = generic.getArguments();
      if (args != null && !args.isEmpty()) {
        sb.append('<');
        for (int i = 0; i < args.size(); i++) {
          if (i > 0) {
            sb.append(", ");
          }
          VarType arg = args.get(i);
          sb.append(arg == null ? "?" : typeName(arg));
        }
        sb.append('>');
      }
      switch (generic.getWildcard()) {
        case GenericType.WILDCARD_EXTENDS -> sb.insert(0, "? extends ");
        case GenericType.WILDCARD_SUPER -> sb.insert(0, "? super ");
        default -> {
        }
      }
    }

    sb.append("[]".repeat(Math.max(0, type.arrayDim)));
    return sb.toString();
  }

  public static String simpleClassName(@Nullable String internalName) {
    if (internalName == null) {
      return "<nullclass>";
    }
    int idx = internalName.lastIndexOf('/');
    return idx >= 0 ? internalName.substring(idx + 1) : internalName;
  }

  // *****************************************************************************
  // statements
  // *****************************************************************************

  /**
   * Whether statement ids are relevant: they are used to build labels and edge targets until labels are finalized.
   */
  public static boolean showStatIds(DecompilePhase phase) {
    return phase.isBefore(DecompilePhase.POST_PROCESSING);
  }

  /**
   * Appends the common inlays of a statement's header line: its id and flags.
   */
  public static void headerInlays(DebugText t, Statement stat, DecompilePhase phase) {
    t.inlayIf(showStatIds(phase), InlayKind.ID, "#" + stat.id);
    t.inlayIf(stat.isPhantom(), InlayKind.FLAG, "phantom");

    if (phase == DecompilePhase.STRUCTURING) {
      t.inlayIf(stat.isCopied(), InlayKind.FLAG, "copied");
      t.inlayIf(stat.isMonitorEnter(), InlayKind.FLAG, "monitorenter");
      t.inlayIf(stat.containsMonitorExit(), InlayKind.FLAG, "monitorexit");

      for (StatEdge edge : stat.getSuccessorEdges(StatEdge.TYPE_EXCEPTION)) {
        t.inlay(InlayKind.FLOW, "exc→#" + edge.getDestination().id);
      }
    }
  }

  /**
   * Appends the variable definitions of a statement.
   */
  public static void prologue(DebugText t, Statement stat, DecompilePhase phase) {
    if (!stat.getVarDefinitions().isEmpty()) {
      t.exprLines(stat.getVarDefinitions(), phase, 0);
    }
  }

  /**
   * Appends the label line of a statement, if it is labeled.
   */
  public static void label(DebugText t, Statement stat) {
    if (stat.isLabeled()) {
      t.ensureNl();
      t.text("label" + stat.id + ":").nl();
    }
  }

  /**
   * Appends the successor edges of a statement, except those in {@code excluded}. Jumps (break, continue, finally exit)
   * are written as lines, regular edges are written as inlays during structuring.
   */
  public static void edges(DebugText t, Statement stat, DecompilePhase phase, Collection<StatEdge> excluded) {
    t.ensureNl();

    List<String> regular = new ArrayList<>();
    for (StatEdge edge : stat.getAllSuccessorEdges()) {
      if (excluded.contains(edge)) {
        continue;
      }

      switch (edge.getType()) {
        case StatEdge.TYPE_REGULAR -> {
          if (phase == DecompilePhase.STRUCTURING) {
            regular.add("→#" + edge.getDestination().id);
          }
        }
        case StatEdge.TYPE_EXCEPTION -> {
          // shown in the header
        }
        default -> edgeLine(t, edge, phase);
      }
    }

    if (!regular.isEmpty()) {
      for (String str : regular) {
        t.inlay(InlayKind.FLOW, str);
      }
      t.nl();
    }
  }

  /**
   * Appends a single jump edge as a line, e.g. {@code break label12;}.
   */
  public static void edgeLine(DebugText t, StatEdge edge, DecompilePhase phase) {
    t.ensureNl();
    switch (edge.getType()) {
      case StatEdge.TYPE_BREAK -> t.text("break");
      case StatEdge.TYPE_CONTINUE -> t.text("continue");
      case StatEdge.TYPE_FINALLYEXIT -> t.text("finallyexit");
      case StatEdge.TYPE_REGULAR -> t.text("goto");
      case StatEdge.TYPE_EXCEPTION -> t.text("throwto");
      default -> t.text("edge" + edge.getType());
    }

    if (edge.labeled && edge.closure != null && (edge.getType() == StatEdge.TYPE_BREAK || edge.getType() == StatEdge.TYPE_CONTINUE)) {
      t.text(" label" + edge.closure.id);
    }
    t.text(";");

    t.inlay(InlayKind.FLOW, "→#" + edge.getDestination().id);
    if (phase.isAtLeast(DecompilePhase.MAIN_LOOP)) {
      t.inlayIf(!edge.explicit, InlayKind.FLOW, "implicit");
      t.inlayIf(edge.labeled && edge.closure == null, InlayKind.FLOW, "noclosure");
    }
    t.inlayIf(edge.phantomContinue, InlayKind.FLAG, "phantomContinue");
    t.nl();
  }

  /**
   * Appends the opening line text of a basic block. It is owned by a node keyed by the block, so that it can be followed
   * from the control flow graph into the basic block statement.
   */
  public static void blockOpen(DebugText t, BasicBlock block) {
    DebugText open = DebugText.forOther("b" + block.id + "/open", DebugText.NodeKind.OTHER, "BlockStart");
    open.text("block {");
    t.child(open, 0);
  }

  public static void blockClose(DebugText t, BasicBlock block) {
    t.ensureNl();
    DebugText close = DebugText.forOther("b" + block.id + "/close", DebugText.NodeKind.OTHER, "BlockEnd");
    close.text("}");
    t.child(close, 0);
  }

  /**
   * Appends an instruction sequence, one instruction per line, each as its own node (keyed by its bytecode offset, so
   * that instructions can be followed from the raw bytecode through the control flow graph into basic blocks).
   */
  public static void instructions(DebugText t, @Nullable InstructionSequence seq) {
    if (seq == null) {
      t.text("<no instructions>").nl();
      return;
    }
    t.list(instructionNodes(seq, false), "", "", true, 0);
  }

  public static List<DebugText> instructionNodes(Iterable<Instruction> seq, boolean raw) {
    List<DebugText> nodes = new ArrayList<>();
    for (Instruction instr : seq) {
      nodes.add(instructionNode(instr, raw));
    }
    return nodes;
  }

  public static DebugText instructionNode(Instruction instr, boolean raw) {
    DebugText node = DebugText.forOther("i" + instr.startOffset, DebugText.NodeKind.OTHER, "Instruction");
    node.inlay(InlayKind.ID, String.valueOf(instr.startOffset));
    node.text(instruction(instr, raw));
    return node;
  }

  public static String instruction(Instruction instr) {
    return instruction(instr, false);
  }

  /**
   * Formats an instruction. Constant pool references are resolved, and jump targets are shown as absolute offsets.
   *
   * @param raw whether to show the instruction as it is encoded in the class file, before the opcode normalization done
   *            while parsing (e.g. {@code iload_1} instead of {@code iload 1}, {@code iconst_2} instead of
   *            {@code bipush 2}, and {@code goto_w} instead of {@code goto})
   */
  public static String instruction(Instruction instr, boolean raw) {
    StringBuilder sb = new StringBuilder();
    int opcode = instr.opcode;
    if (raw) {
      String rawName = rawName(instr);
      if (rawName != null) {
        return rawName;
      }
      if (instr.wide) {
        sb.append("wide ");
      }
    }
    sb.append(TextUtil.getInstructionName(opcode));

    if (instr instanceof JumpInstruction) {
      sb.append(" @").append(instr.startOffset + instr.operand(0));
      return sb.toString();
    }
    if (instr instanceof SwitchInstruction) {
      // default, then (low, high, offsets...) or (npairs, (key, offset)...)
      sb.append(" default @").append(instr.startOffset + instr.operand(0));
      if (opcode == CodeConstants.opc_tableswitch) {
        sb.append(", ").append(instr.operand(1)).append("..").append(instr.operand(2));
      } else {
        sb.append(", ").append(instr.operand(1)).append(" cases");
      }
      return sb.toString();
    }

    for (int i = 0; i < instr.operandsCount(); i++) {
      sb.append(' ');
      String constant = i == 0 ? constant(opcode, instr.operand(i)) : null;
      sb.append(constant != null ? constant : String.valueOf(instr.operand(i)));
    }
    return sb.toString();
  }

  private static final String[] LOAD_STORE_PREFIX = {"i", "l", "f", "d", "a"};

  /**
   * The class file name of a short form instruction that was normalized while parsing, or null.
   */
  private static @Nullable String rawName(Instruction instr) {
    int opcode = instr.opcode;
    if (opcode == CodeConstants.opc_bipush && instr.length == 1) {
      int value = instr.operand(0);
      return "iconst_" + (value == -1 ? "m1" : String.valueOf(value));
    }
    if (opcode >= CodeConstants.opc_iload && opcode <= CodeConstants.opc_aload && instr.length == 1) {
      return LOAD_STORE_PREFIX[opcode - CodeConstants.opc_iload] + "load_" + instr.operand(0);
    }
    if (opcode >= CodeConstants.opc_istore && opcode <= CodeConstants.opc_astore && instr.length == 1) {
      return LOAD_STORE_PREFIX[opcode - CodeConstants.opc_istore] + "store_" + instr.operand(0);
    }
    if ((opcode == CodeConstants.opc_goto || opcode == CodeConstants.opc_jsr) && instr.length == 5) {
      return (opcode == CodeConstants.opc_goto ? "goto_w @" : "jsr_w @") + (instr.startOffset + instr.operand(0));
    }
    return null;
  }

  /**
   * Resolves a constant pool operand for display, or returns null if the operand is not a constant pool index.
   */
  private static @Nullable String constant(int opcode, int index) {
    boolean link = opcode >= CodeConstants.opc_getstatic && opcode <= CodeConstants.opc_invokeinterface;
    boolean cls = opcode == CodeConstants.opc_new || opcode == CodeConstants.opc_anewarray || opcode == CodeConstants.opc_checkcast
      || opcode == CodeConstants.opc_instanceof || opcode == CodeConstants.opc_multianewarray;
    boolean ldc = opcode == CodeConstants.opc_ldc || opcode == CodeConstants.opc_ldc_w || opcode == CodeConstants.opc_ldc2_w;
    boolean indy = opcode == CodeConstants.opc_invokedynamic;
    if (!link && !cls && !ldc && !indy) {
      return null;
    }

    try {
      StructClass cl = DecompilerContext.getContextProperty(DecompilerContext.CURRENT_CLASS);
      if (cl == null) {
        return null;
      }
      ConstantPool pool = cl.getPool();
      if (link) {
        LinkConstant ln = pool.getLinkConstant(index);
        return simpleClassName(ln.classname) + "." + ln.elementname;
      }
      if (indy) {
        LinkConstant ln = pool.getLinkConstant(index);
        return "#" + ln.index1 + " " + ln.elementname;
      }
      PooledConstant constant = pool.getConstant(index);
      if (constant instanceof PrimitiveConstant prim) {
        if (cls || prim.type == CodeConstants.CONSTANT_Class) {
          String name = prim.getString();
          return name.startsWith("[") ? name : simpleClassName(name) + (ldc ? ".class" : "");
        }
        if (prim.type == CodeConstants.CONSTANT_String) {
          String str = prim.getString();
          if (str.length() > 24) {
            str = str.substring(0, 21) + "...";
          }
          return "\"" + str + "\"";
        }
        return String.valueOf(prim.value);
      }
      return null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Formats a code type for inlays.
   */
  public static String codeType(CodeType type) {
    return type.name().toLowerCase(Locale.ROOT);
  }
}
