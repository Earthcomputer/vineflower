// Copyright 2000-2018 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package org.jetbrains.java.decompiler.modules.decompiler.stats;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.code.CodeConstants;
import org.jetbrains.java.decompiler.code.Instruction;
import org.jetbrains.java.decompiler.code.InstructionSequence;
import org.jetbrains.java.decompiler.code.cfg.BasicBlock;
import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.main.collectors.CounterContainer;
import org.jetbrains.java.decompiler.modules.decompiler.ExprProcessor;
import org.jetbrains.java.decompiler.modules.decompiler.exps.*;
import org.jetbrains.java.decompiler.util.StartEndPair;
import org.jetbrains.java.decompiler.util.TextBuffer;

import java.util.ArrayList;
import java.util.List;
import org.jetbrains.java.decompiler.util.debug.DebugJava;
import org.jetbrains.java.decompiler.util.debug.DebugText;
import org.jetbrains.java.decompiler.util.debug.DecompilePhase;
import org.jetbrains.java.decompiler.util.debug.InlayKind;

public final class BasicBlockStatement extends Statement {

  // *****************************************************************************
  // private fields
  // *****************************************************************************

  private final BasicBlock block;
  private boolean removableMonitorexit;
  // While expressions are built (for the decompilation animation only): the expressions built so far, and the index of
  // the next instruction to process
  private @Nullable List<Exprent> debugBuiltExprents;
  private int debugNextInstruction;

  // *****************************************************************************
  // constructors
  // *****************************************************************************

  public BasicBlockStatement(BasicBlock block) {

    super(StatementType.BASIC_BLOCK, block.id);

    this.block = block;

    CounterContainer coun = DecompilerContext.getCounterContainer();
    if (id >= coun.getCounter(CounterContainer.STATEMENT_COUNTER)) {
      coun.setCounter(CounterContainer.STATEMENT_COUNTER, id + 1);
    }

    Instruction instr = block.getLastInstruction();
    if (instr != null) {
      if (instr.group == CodeConstants.GROUP_JUMP && instr.opcode != CodeConstants.opc_goto) {
        lastBasicType = LastBasicType.IF;
      }
      else if (instr.group == CodeConstants.GROUP_SWITCH) {
        lastBasicType = LastBasicType.SWITCH;
      }
    }

    // monitorenter and monitorexits
    buildMonitorFlags();
  }

  /**
   * Shows the block as partially converted to expressions in the decompilation animation, or as before when
   * {@code built} is null.
   */
  public void setDebugProgress(@Nullable List<Exprent> built, int nextInstruction) {
    this.debugBuiltExprents = built;
    this.debugNextInstruction = nextInstruction;
  }

  @Override
  public void markMonitorexitDead() {
    InstructionSequence seq = this.getBlock().getSeq();

    if (seq != null && !seq.isEmpty()) {
      for (int i = 0; i < seq.length(); i++) {
        if (seq.getInstr(i).opcode == CodeConstants.opc_monitorexit) {
          this.setRemovableMonitorexit(true);
          break;
        }
      }
    }
  }

  @Override
  public BasicBlockStatement getBasichead() {
    return this;
  }

  // *****************************************************************************
  // public methods
  // *****************************************************************************


  @Override
  protected void appendDebugBody(DebugText text, DecompilePhase phase) {
    DebugJava.label(text, this);
    if (exprents == null && debugBuiltExprents != null) {
      // Expressions are being built: the expressions so far, then the instructions left
      DebugJava.blockOpen(text, block);
      DebugJava.headerInlays(text, this, phase);
      text.nl();
      text.exprLines(debugBuiltExprents, phase, 1);
      List<Instruction> rest = new ArrayList<>();
      for (int i = debugNextInstruction; i < block.getSeq().length(); i++) {
        rest.add(block.getSeq().getInstr(i));
      }
      text.list(DebugJava.instructionNodes(rest, false), "", "", true, 1);
      DebugJava.blockClose(text, block);
      text.nl();
    } else if (exprents == null || phase == DecompilePhase.STRUCTURING) {
      // Expressions have not been built yet, show the raw instructions. The braces and instructions are keyed by the
      // basic block and the instruction offsets, the same as in the control flow graph. While statements are built,
      // the expressions are only ever temporary (finally processing builds them to analyse the code, then builds the
      // statements again from the graph), so the instructions are shown, as they are in the graph.
      DebugJava.blockOpen(text, block);
      DebugJava.headerInlays(text, this, phase);
      // A block that was removed from the graph (e.g. a copy of the code of a finally), before the statements are built
      // again
      boolean removed = phase == DecompilePhase.STRUCTURING && block.isRemovedFromGraph();
      text.inlayIf(removed, InlayKind.FLAG, "removed from graph");
      text.nl();
      text.list(DebugJava.instructionNodes(removed ? List.of() : block.getSeq(), false), "", "", true, 1);
      DebugJava.blockClose(text, block);
      text.nl();
    } else {
      DebugJava.headerInlays(text, this, phase);
      text.inlayIf(removableMonitorexit, InlayKind.FLAG, "removableMonitorexit");
      if (exprents.isEmpty()) {
        text.ensureNl();
      } else {
        text.exprLines(exprents, phase, 0);
      }
    }
  }

  @Override
  public TextBuffer toJava(int indent) {
    TextBuffer tb = ExprProcessor.listToJava(varDefinitions, indent);
    boolean islabeled = isLabeled();
    if (islabeled) {
      tb.appendIndent(indent).append("label").append(id).append(':').append("// $VF: Invalid label!").appendLineSeparator();
    }

    tb.append(ExprProcessor.listToJava(exprents, indent));
    return tb;
  }

  @Override
  public Statement getSimpleCopy() {

    BasicBlock newblock = new BasicBlock(
      DecompilerContext.getCounterContainer().getCounterAndIncrement(CounterContainer.STATEMENT_COUNTER));

    InstructionSequence seq = new InstructionSequence();
    for (var instr : block.getSeq()) {
      seq.addInstruction(instr.clone());
    }

    newblock.setSeq(seq);

    return markCopy(new BasicBlockStatement(newblock));
  }

  // TODO: cache this?
  @Override
  public @Nullable List<VarExprent> getImplicitlyDefinedVars() {
    if (getExprents() != null && getExprents().size() > 0) {
      List<VarExprent> vars = new ArrayList<>();
      List<Exprent> exps = getExprents();

      for (Exprent exp : exps) {
        List<Exprent> inner = exp.getAllExprents(true);
        inner.add(exp);

        for (Exprent exprent : inner) {
          if (exprent instanceof FunctionExprent func && func.getFuncType() == FunctionExprent.FunctionType.INSTANCEOF) {
            if (func.getLstOperands().size() > 2) {
              vars.addAll(((Pattern) func.getLstOperands().get(2)).getPatternVars());
            }
          }
        }
      }

      return vars;
    }

    return null;
  }

  public boolean isRemovableMonitorexit() {
    return removableMonitorexit;
  }

  public void setRemovableMonitorexit(boolean removableMonitorexit) {
    this.removableMonitorexit = removableMonitorexit;
  }

  public static BasicBlockStatement create() {
    BasicBlockStatement stat = new BasicBlockStatement(new BasicBlock(DecompilerContext.getCounterContainer().getCounterAndIncrement(CounterContainer.STATEMENT_COUNTER)));
    stat.setExprents(new ArrayList<>());

    return stat;
  }

  @Override
  public boolean hasBasicSuccEdge() {
    return true;
  }

  // *****************************************************************************
  // getter and setter methods
  // *****************************************************************************

  public BasicBlock getBlock() {
    return block;
  }

  // TODO: is this allowed? SecondaryFunctionsHelper says "only head expressions can be replaced!"
  @Override
  public void replaceExprent(Exprent oldexpr, Exprent newexpr) {
    for (int i = 0; i < this.exprents.size(); i++) {
      if (this.exprents.get(i) == oldexpr) {
        this.exprents.set(i, newexpr);
      }
    }
  }

  @Override
  public StartEndPair getStartEndRange() {
    if (block.size() > 0) {
      return new StartEndPair(block.getStartInstruction(), block.getEndInstruction());
    } else {
      return new StartEndPair(0, 0);
    }
  }
}
