// Copyright 2000_2021 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package org.jetbrains.java.decompiler.main.rels;

import org.jetbrains.java.decompiler.api.java.JavaPassLocation;
import org.jetbrains.java.decompiler.api.plugin.LanguageSpec;
import org.jetbrains.java.decompiler.api.plugin.pass.PassContext;
import org.jetbrains.java.decompiler.code.CodeConstants;
import org.jetbrains.java.decompiler.code.FullInstructionSequence;
import org.jetbrains.java.decompiler.code.cfg.ControlFlowGraph;
import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.main.collectors.CounterContainer;
import org.jetbrains.java.decompiler.main.decompiler.CancelationManager;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.plugins.PluginContext;
import org.jetbrains.java.decompiler.modules.code.DeadCodeHelper;
import org.jetbrains.java.decompiler.modules.decompiler.*;
import org.jetbrains.java.decompiler.modules.decompiler.decompose.DomHelper;
import org.jetbrains.java.decompiler.modules.code.ExceptionDeobfuscator;
import org.jetbrains.java.decompiler.modules.decompiler.flow.DirectGraph;
import org.jetbrains.java.decompiler.modules.decompiler.flow.FlattenStatementsHelper;
import org.jetbrains.java.decompiler.modules.decompiler.stats.RootStatement;
import org.jetbrains.java.decompiler.modules.decompiler.vars.VarProcessor;
import org.jetbrains.java.decompiler.struct.StructClass;
import org.jetbrains.java.decompiler.struct.StructMethod;
import org.jetbrains.java.decompiler.struct.gen.MethodDescriptor;
import org.jetbrains.java.decompiler.util.DotExporter;
import org.jetbrains.java.decompiler.util.debug.CfgDebugText;
import org.jetbrains.java.decompiler.util.debug.DecompilePhase;
import org.jetbrains.java.decompiler.util.debug.ManimExporter;

import java.io.IOException;

public class MethodProcessor implements Runnable {
  public static ThreadLocal<RootStatement> debugCurrentlyDecompiling = ThreadLocal.withInitial(() -> null);
  public static ThreadLocal<ControlFlowGraph> debugCurrentCFG = ThreadLocal.withInitial(() -> null);
  public static ThreadLocal<DecompileRecord> debugCurrentDecompileRecord = ThreadLocal.withInitial(() -> null);
  public final Object lock = new Object();

  private final StructClass klass;
  private final StructMethod method;
  private final MethodDescriptor methodDescriptor;
  private final VarProcessor varProc;
  private final LanguageSpec spec;
  private final DecompilerContext parentContext;

  private volatile RootStatement root;
  private volatile Throwable error;
  private volatile boolean finished = false;

  public MethodProcessor(StructClass klass,
                         StructMethod method,
                         MethodDescriptor methodDescriptor,
                         VarProcessor varProc,
                         LanguageSpec spec,
                         DecompilerContext parentContext) {
    this.klass = klass;
    this.method = method;
    this.methodDescriptor = methodDescriptor;
    this.varProc = varProc;
    this.spec = spec;
    this.parentContext = parentContext;
  }

  @Override
  public void run() {
    error = null;
    root = null;

    try {
      DecompilerContext.setCurrentContext(parentContext);
      root = codeToJava(klass, method, methodDescriptor, varProc, spec);
    }
    catch (CancelationManager.CanceledException e) {
      throw e;
    }
    catch (Throwable t) {
      error = t;
    }
    finally {
      DecompilerContext.setCurrentContext(null);
    }

    finished = true;
    synchronized (lock) {
      lock.notifyAll();
    }
  }

  public static RootStatement codeToJava(StructClass cl, StructMethod mt, MethodDescriptor md, VarProcessor varProc, LanguageSpec spec) throws IOException {
    CancelationManager.checkCanceled();

    debugCurrentlyDecompiling.set(null);
    debugCurrentCFG.set(null);
    debugCurrentDecompileRecord.set(null);

    boolean isInitializer = CodeConstants.CLINIT_NAME.equals(mt.getName()); // for now static initializer only
    PluginContext pluginContext = PluginContext.getCurrentContext();

    DecompileRecord decompileRecord = new DecompileRecord(mt, DecompilePhase.CONTROL_FLOW);
    decompileRecord.setListener(ManimExporter.methodListener(cl, mt));
    debugCurrentDecompileRecord.set(decompileRecord);

    mt.expandData(cl);
    FullInstructionSequence seq = mt.getInstructionSequence();
    // Opcodes are normalized while parsing (e.g. iload_1 becomes iload 1), the raw form is only used for debug output
    decompileRecord.bytecode("Bytecode", seq, true);
    decompileRecord.bytecode("NormalizeOpcodes", seq, false);

    ControlFlowGraph graph = new ControlFlowGraph(seq);
    debugCurrentCFG.set(graph);
    DotExporter.toDotFile(graph, mt, "cfgConstructed", true);
    decompileRecord.graph("BuildControlFlowGraph", graph, () -> CfgDebugText.blockBoundaries(seq));

    DecompilerContext.getCounterContainer().setCounter(CounterContainer.VAR_COUNTER, mt.getLocalVariables());

    DeadCodeHelper.removeDeadBlocks(graph);
    decompileRecord.graph("RemoveDeadBlocks", graph);

    if (mt.getBytecodeVersion().hasJsr() || DecompilerContext.getOption(IFernflowerPreferences.FORCE_JSR_INLINE)) {
      graph.inlineJsr(cl, mt);
      decompileRecord.graph("InlineJsr", graph);
    }

    // TODO: move to the start, before jsr inlining
    DeadCodeHelper.connectDummyExitBlock(graph);
    decompileRecord.graph("ConnectDummyExit", graph, () -> CfgDebugText.exits(graph));

    DeadCodeHelper.removeGotos(graph, decompileRecord);
    decompileRecord.graph("RemoveGotos", graph);

    if (spec != null) {
      PassContext pctx = new PassContext(null, graph, mt, cl, varProc, decompileRecord);
      spec.cfgPass.run(pctx);

      decompileRecord.setPhase(DecompilePhase.STRUCTURING, null);
      RootStatement root = spec.graphParser.createStatement(graph, mt);

      pctx.setRoot(root);
      spec.pass.run(pctx);

      return pctx.getRoot();
    }

    PassContext pctx = new PassContext(null, graph, mt, cl, varProc, decompileRecord);

    pluginContext.runPasses(JavaPassLocation.CFG_CONSTRUCTION, pctx);

    ExceptionDeobfuscator.removeCircularRanges(graph, decompileRecord.getListener() != null ? decompileRecord : null);
    decompileRecord.graph("RemoveCircularRanges", graph);

    ExceptionDeobfuscator.restorePopRanges(graph, decompileRecord.getListener() != null ? decompileRecord : null);
    decompileRecord.graph("RestorePopRanges", graph);

    if (DecompilerContext.getOption(IFernflowerPreferences.REMOVE_EMPTY_RANGES)) {
      ExceptionDeobfuscator.removeEmptyRanges(graph);
      decompileRecord.graph("RemoveEmptyRanges", graph);
    }

    if (DecompilerContext.getOption(IFernflowerPreferences.ENSURE_SYNCHRONIZED_MONITOR)) {
      // special case: search for 'synchronized' ranges w/o monitorexit instruction (as generated by Kotlin and Scala)
      DeadCodeHelper.extendSynchronizedRangeToMonitorexit(graph);
      decompileRecord.graph("ExtendSynchronizedRanges", graph);
    }

    if (DecompilerContext.getOption(IFernflowerPreferences.INCORPORATE_RETURNS)) {
      // special case: single return instruction outside of a protected range
      DeadCodeHelper.incorporateValueReturns(graph);
      decompileRecord.graph("IncorporateReturns", graph);
    }

    //		ExceptionDeobfuscator.restorePopRanges(graph);
    ExceptionDeobfuscator.insertEmptyExceptionHandlerBlocks(graph, decompileRecord.getListener() != null ? decompileRecord : null);
    decompileRecord.graph("InsertEmptyHandlerBlocks", graph);

    DeadCodeHelper.mergeBasicBlocks(graph, decompileRecord);
    decompileRecord.graph("MergeBasicBlocks", graph);

    if (ExceptionDeobfuscator.hasObfuscatedExceptions(graph)) {
      DotExporter.toDotFile(graph, mt, "cfgExceptionsPre", true);

      if (!ExceptionDeobfuscator.handleMultipleEntryExceptionRanges(graph)) {
        DecompilerContext.getLogger().writeMessage("Found multiple entry exception ranges which could not be splitted", IFernflowerLogger.Severity.WARN);
        graph.addComment("$VF: Could not handle exception ranges with multiple entries");
        graph.addErrorComment = true;
      }

      DotExporter.toDotFile(graph, mt, "cfgMultipleExceptionEntry", true);
      ExceptionDeobfuscator.insertDummyExceptionHandlerBlocks(graph, mt.getBytecodeVersion());
      DotExporter.toDotFile(graph, mt, "cfgMultipleExceptionDummyHandlers", true);
      decompileRecord.graph("HandleObfuscatedExceptions", graph);
    }

    pluginContext.runPasses(JavaPassLocation.CFG_PRE_STATEMENT, pctx);

    DotExporter.toDotFile(graph, mt, "cfgParsed", true);
    decompileRecord.setPhase(DecompilePhase.STRUCTURING, null);
    RootStatement root = DomHelper.parseGraph(graph, mt, 0);
    // Only notifies the listener: the intermediate states of statement building are recorded as substeps of this stage
    decompileRecord.record("BuildStatements", root, false);

    decompileRecord.add("Initial", root);

    debugCurrentlyDecompiling.set(root);

    FinallyProcessor fProc = new FinallyProcessor(mt, md, varProc);
    int finallyProcessed = 0;

    while (fProc.iterateGraph(cl, mt, root, graph)) {
      finallyProcessed++;
      RootStatement oldRoot = root;
      decompileRecord.add("ProcessFinallyOld_" + finallyProcessed, root);
      DotExporter.toDotFile(graph, mt, "cfgProcessFinally_" + finallyProcessed, true);

      root = DomHelper.parseGraph(graph, mt, finallyProcessed);
      root.addComments(oldRoot);

      decompileRecord.add("ProcessFinally_" + finallyProcessed, root);

      debugCurrentCFG.set(graph);
      debugCurrentlyDecompiling.set(root);
    }

    // In rare cases, the final round of finally processing can reveal another synchronized statement. Try to parse it now.
    decompileRecord.record("BuildFinallySynchronized", root, DomHelper.buildSynchronized(root));

    if (finallyProcessed > 0) {
      decompileRecord.add("ProcessFinally_Post", root);
    }

    // remove synchronized exception handler
    // not until now because of comparison between synchronized statements in the finally cycle
    decompileRecord.record("RemoveSynchronizedHandler", root, DomHelper.removeSynchronizedHandler(root));

    root.buildContentFlags();

    //		LabelHelper.lowContinueLabels(root, new HashSet<StatEdge>());

    SequenceHelper.condenseSequences(root);
    decompileRecord.add("CondenseSequences", root);

    ClearStructHelper.clearStatements(root);
    decompileRecord.add("ClearStatements", root);

    // Put exprents in statements
    decompileRecord.setPhase(DecompilePhase.EXPRESSION_BUILDING, root);
    ExprProcessor proc = new ExprProcessor(md, varProc);
    proc.setRecordSubsteps(true);
    proc.processStatement(root, cl);
    decompileRecord.add("ProcessStatement", root);

    SequenceHelper.condenseSequences(root);
    decompileRecord.add("CondenseSequences_1", root);

    // Process and simplify variables on the stack
    int stackVarsProcessed = 0;
    do {
      stackVarsProcessed++;

      StackVarsProcessor.simplifyStackVars(root, mt, cl);
      decompileRecord.add("SimplifyStackVars_PPMM_" + stackVarsProcessed, root);

      varProc.setVarVersions(root);
      decompileRecord.add("SetVarVersions_PPMM_" + stackVarsProcessed, root);
    } while (decompileRecord.record("FindPPandMM", root, new PPandMMHelper(varProc).findPPandMM(root)));

    pctx = new PassContext(root, graph, mt, cl, varProc, decompileRecord);

    // Process invokedynamic string concat
    if (cl.getVersion().hasIndyStringConcat()) {
      ConcatenationHelper.simplifyStringConcat(root);
      decompileRecord.add("SimplifyStringConcat", root);
    }

    decompileRecord.record("BuildAsserts", root, AssertProcessor.buildAssertions(root));

    // Plugin passes to run before the main decompilation loop
    pluginContext.runPasses(JavaPassLocation.BEFORE_MAIN, pctx);
    root = pctx.getRoot();
    debugCurrentlyDecompiling.set(root);

    // Main loop
    decompileRecord.setPhase(DecompilePhase.MAIN_LOOP, root);
    while (true) {
      decompileRecord.incrementMainLoop();
      decompileRecord.add("Start", root);

      LabelHelper.cleanUpEdges(root);
      decompileRecord.add("CleanupEdges", root);

      if (root.hasLoops()) {
        // Merge loop
        while (true) {

          decompileRecord.incrementMergeLoop();
          decompileRecord.add("MergeLoopStart", root);

          if (decompileRecord.record("EliminateLoops", root, EliminateLoopsHelper.eliminateLoops(root, cl))) {
            continue;
          }

          decompileRecord.record("EnhanceLoops", root, MergeHelper.enhanceLoops(root));

          if (decompileRecord.record("ExtractLoops", root, LoopExtractHelper.extractLoops(root))) {
            continue;
          }

          // Plugin passes to run inside the merge loop
          if (pluginContext.runPasses(JavaPassLocation.IN_LOOP_DECOMP, pctx)) {
            root = pctx.getRoot();
            debugCurrentlyDecompiling.set(root);
            continue;
          }
          root = pctx.getRoot();
          debugCurrentlyDecompiling.set(root);

          if (decompileRecord.record("MergeAllIfs", root, IfHelper.mergeAllIfs(root))) {
            // Continues with merge loop
          } else {
            break;
          }
        }

        decompileRecord.resetMergeLoop();
        decompileRecord.add("MergeLoopEnd", root);
      }

      StackVarsProcessor.simplifyStackVars(root, mt, cl);
      decompileRecord.add("SimplifyStackVars", root);

      varProc.setVarVersions(root);
      decompileRecord.add("SetVarVersions", root);

      LabelHelper.identifyLabels(root);
      decompileRecord.add("IdentifyLabels", root);

      // Apply post processing transformations
      if (decompileRecord.record("IdentifySecondary", root, SecondaryFunctionsHelper.identifySecondaryFunctions(root, varProc))) {
        continue;
      }

      if (decompileRecord.record("intersectionCasts", root, IntersectionCastProcessor.makeIntersectionCasts(root))) {
        continue;
      }

      if (DecompilerContext.getOption(IFernflowerPreferences.PATTERN_MATCHING)) {
        if (cl.getVersion().hasIfPatternMatching()) {
          if (decompileRecord.record("MatchIfPatterns", root, IfPatternMatchProcessor.matchInstanceof(root))) {
            continue;
          }
        }
      }

      if (root.hasSwitch()) {
        boolean changed = false;
        if (SwitchPatternMatchProcessor.hasPatternMatch(root) && SwitchPatternMatchProcessor.processPatternMatching(root, cl)) {
          decompileRecord.add("ProcessSwitchPatternMatch", root);
          changed = true;
        }

        if (SwitchExpressionHelper.hasSwitchExpressions(root) && SwitchExpressionHelper.processSwitchExpressions(root)) {
          decompileRecord.add("ProcessSwitchExpr", root);
          changed = true;
        }

        if (changed) {
          continue;
        }
      }

      if (root.hasTryCatch() && decompileRecord.record("EnhanceTry", root, TryHelper.enhanceTryStats(root, cl))) {
        continue;
      }

      if (decompileRecord.record("InlineSingleBlocks", root, InlineSingleBlockHelper.inlineSingleBlocks(root))) {
        continue;
      }

      // this has to be done last so it does not screw up the formation of for loops
      if (root.hasLoops() && decompileRecord.record("MatchDoWhile", root, MergeHelper.makeDoWhileLoops(root))) {
        continue;
      }

      if (root.hasLoops() && decompileRecord.record("CondenseDo", root, MergeHelper.condenseInfiniteLoopsWithReturn(root))) {
        continue;
      }

      if (root.hasSwitch() && SwitchHelper.simplifySwitches(root, mt, root)) {
        SequenceHelper.condenseSequences(root); // remove empty blocks
        decompileRecord.add("SimplifySwitches", root);

        continue;
      }

      // Apply main loop plugin passes
      if (pluginContext.runPasses(JavaPassLocation.MAIN_LOOP, pctx)) {
        root = pctx.getRoot();
        debugCurrentlyDecompiling.set(root);
        continue;
      }
      root = pctx.getRoot();
      debugCurrentlyDecompiling.set(root);

      // initializer may have at most one return point, so no transformation of method exits permitted
      if (!isInitializer && decompileRecord.record("CondenseExits", root, ExitHelper.condenseExits(root))) {
        continue;
      }

      // FIXME: !!
      //if(EliminateLoopsHelper.eliminateLoops(root)) {
      //  continue;
      //}

      break;
    }
    decompileRecord.resetMainLoop();
    decompileRecord.add("MainLoopEnd", root);
    decompileRecord.setPhase(DecompilePhase.POST_PROCESSING, root);

    // Makes constant returns the same type as the method descriptor
    decompileRecord.record("AdjustReturnType", root, ExitHelper.adjustReturnType(root, md));

    // Remove returns that don't need to exist
    decompileRecord.record("RedundantReturns", root, ExitHelper.removeRedundantReturns(root));

    // Apply post processing transformations
    decompileRecord.record("IdentifySecondary", root, SecondaryFunctionsHelper.identifySecondaryFunctions(root, varProc));

    // Improve synchronized monitor assignments
    decompileRecord.record("ClearSynchronized", root, SynchronizedHelper.cleanSynchronizedVar(root));

    decompileRecord.record("InsertSynchronizedAssignments", root, SynchronizedHelper.insertSink(root, varProc, root));

    // Apply plugin passes before setting variable definitions
    pluginContext.runPasses(JavaPassLocation.AFTER_MAIN, pctx);
    root = pctx.getRoot();
    debugCurrentlyDecompiling.set(root);

    varProc.setVarDefinitions(root);
    decompileRecord.add("SetVarDefinitions", root);

    // Make sure to update assignments after setting the var definitions!
    decompileRecord.record("UpdateAssignments", root, SecondaryFunctionsHelper.updateAssignments(root));

    // Hide empty default edges caused by switch statement processing
    if (root.hasSwitch()) {
      decompileRecord.record("HideEmptyDefault", root, LabelHelper.hideDefaultSwitchEdges(root));
    }

    decompileRecord.record("QualifyGenericChains", root, GenericsProcessor.qualifyChains(root));

    decompileRecord.record("CanonicalizeCasts", root, ExprProcessor.canonicalizeCasts(root));

    // Apply plugin passes after setting variable definitions
    pluginContext.runPasses(JavaPassLocation.AT_END, pctx);
    root = pctx.getRoot();
    debugCurrentlyDecompiling.set(root);

    // must be the last invocation, because it makes the statement structure inconsistent
    // FIXME: new edge type needed
    decompileRecord.record("ReplaceContinues", root, LabelHelper.replaceContinueWithBreak(root));

    // Mark oddities in the decompiled code (left behind monitors, <unknown> variables, etc.)
    // No decompile record as statement structure is not modified
    ExprProcessor.markExprOddities(root);
    decompileRecord.record("MarkOddities", root, false);

    DotExporter.toDotFile(root, mt, "finalStatement");

    if (DotExporter.DUMP_DOTS) {
      FlattenStatementsHelper flatten = new FlattenStatementsHelper();
      DirectGraph digraph = flatten.buildDirectGraph(root);
      DotExporter.toDotFile(digraph, mt, "finalStatementDigraph");
    }

    // Debug print the decompile record
    DotExporter.toDotFile(decompileRecord, mt, "decompileRecord", false);

    mt.releaseResources();

    return root;
  }

  public RootStatement getResult() throws Throwable {
    Throwable t = error;
    if (t != null) throw t;
    return root;
  }

  public boolean isFinished() {
    return finished;
  }
}
