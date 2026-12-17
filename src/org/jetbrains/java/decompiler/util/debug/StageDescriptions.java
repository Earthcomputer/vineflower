package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Short descriptions of what each decompilation stage does, shown below the stage title in the animation. Keep them
 * to one line of about 70 characters, and describe the effect on the code rather than the implementation.
 */
public final class StageDescriptions {
  private record Entry(Pattern pattern, String description) {
  }

  private static final List<Entry> ENTRIES = new ArrayList<>();

  static {
    // Phases: the display switches to what matters for the stages that follow
    register("Control flow graph", "Next: the bytecode is analysed as a graph of basic blocks");
    register("Structuring", "Next: statements are built from the graph; the display shows their structure");
    register("Expression building", "Next: the instructions become expressions; types and stack vars are shown");
    register("Main loop", "Next: the structure is simplified, repeatedly, until nothing changes");
    register("Post processing", "Next: final touches, such as declaring variables");
    register("Class processing", "Next: the class as a whole, with its nested classes and fields");
    register("Writing", "Next: the class is written as Java");

    // Bytecode and control flow graph
    register("Bytecode", "The method's instructions, as stored in the class file");
    register("NormalizeOpcodes", "Short forms such as iload_1 and iconst_2 are read as their general form");
    register("BuildControlFlowGraph", "The instructions are split into basic blocks, linked by the jumps between them");
    register("RemoveDeadBlocks", "Removes blocks that can never be reached");
    register("InlineJsr", "Copies old-style finally subroutines (jsr/ret) into each place that calls them");
    register("ConnectDummyExit", "Links every block that leaves the method to a single exit block");
    register("RemoveGotos", "Removes goto instructions: their jump is already an edge between blocks");
    register("RemoveCircularRanges", "Splits exception ranges whose handler lies inside the code they protect");
    register("RestorePopRanges", "Repairs exception ranges around handlers that discard the exception");
    register("RemoveEmptyRanges", "Removes exception ranges that protect no code");
    register("ExtendSynchronizedRanges", "Extends synchronized ranges that end without a monitorexit");
    register("IncorporateReturns", "Copies a shared return into the try blocks that jump to it");
    register("InsertEmptyHandlerBlocks", "Gives each exception handler a block of its own to start with");
    register("MergeBasicBlocks", "Merges blocks that always run one right after the other");
    register("HandleObfuscatedExceptions", "Splits exception ranges that can be entered in several places");

    // Statement building
    register("BuildStatements", "Finds ifs, loops, switches, try/catch and sequences in the graph, inside out");
    register("Initial", "The statement tree, as built from the graph");
    register("ProcessFinallyOld_\\d+", "Finds a finally block, and removes the copies of its code javac inlined");
    register("ProcessFinally_\\d+", "Builds the statements again from the graph, now without the copies");
    register("ProcessFinally_Post", "Rebuilds the statements after finally processing");
    register("BuildFinallySynchronized", "Turns try/finally blocks that release a monitor into synchronized blocks");
    register("RemoveSynchronizedHandler", "Removes the handler that releases the monitor when an exception is thrown");
    register("CondenseSequences(_\\d+)?", "Flattens sequences nested in sequences");
    register("ClearStatements", "Clears what was only needed while building statements, e.g. exception edges");

    // Expression building
    register("ProcessStatement", "Simulates the operand stack to turn each block's instructions into expressions");
    // Later registrations take precedence: the general pattern first
    register("SimplifyStackVars_PPMM_\\d+", "Inlines stack variables again, in case ++ and -- made more possible");
    register("SimplifyStackVars_PPMM_1", "Inlines the stack variables (var10000...) into the expressions using them");
    register("SimplifyStackVars", "Inlines variables again, after this iteration's changes to the structure");
    register("SetVarVersions(_PPMM_\\d+)?", "Splits variables reused for unrelated values into separate variables");
    register("FindPPandMM", "Turns x = x + 1 and x = x - 1 into ++x and --x");
    register("SimplifyStringConcat", "Turns string concatenation calls back into + expressions");
    register("BuildAsserts", "Turns the $assertionsDisabled check and throw back into assert statements");

    // Main loop
    register("Start", "A new iteration of the main loop, which repeats until nothing changes");
    register("MergeLoopStart", "A new iteration of the loop that merges loops and ifs");
    register("MergeLoopEnd", "End of the loop that merges loops and ifs");
    register("MainLoopEnd", "End of the main loop: nothing changed in the last iteration");
    register("CleanupEdges", "Marks every jump as an explicit, labeled break or continue, to be decided again");
    register("EliminateLoops", "Removes loops whose body never runs more than once");
    register("EnhanceLoops", "Turns while (true) loops into while, do-while and for loops");
    register("ExtractLoops", "Moves code that only runs after the last iteration out of the loop");
    register("MergeAllIfs", "Merges nested and consecutive ifs into conditions with && and ||");
    register("IdentifyLabels", "Decides which jumps must be written, and which of them need a label");
    register("IdentifySecondary", "Rewrites low-level comparisons and conditions as Java operators");
    register("intersectionCasts", "Turns casts to several types into intersection casts (A & B)");
    register("MatchIfPatterns", "Turns instanceof checks followed by a cast into pattern matching");
    register("ProcessSwitchPatternMatch", "Turns the bytecode of pattern matching switches back into patterns");
    register("ProcessSwitchExpr", "Turns switches that produce a value into switch expressions");
    register("EnhanceTry", "Merges nested try statements, and builds try-with-resources");
    register("InlineSingleBlocks", "Moves blocks reached by a single break to where the break is");
    register("MatchDoWhile", "Turns loops that test their condition at the end into do-while loops");
    register("CondenseDo", "Moves the return ending an infinite loop's last iteration after the loop");
    register("SimplifySwitches", "Recovers switches on strings and enums from their lookup code");
    register("CondenseExits", "Replaces jumps to a lone return or throw with the return or throw itself");

    // Post processing
    register("AdjustReturnType", "Gives returned constants the method's return type");
    register("RedundantReturns", "Removes returns at the end of void methods");
    register("ClearSynchronized", "Removes the variable that holds the monitor of synchronized blocks");
    register("InsertSynchronizedAssignments", "Stores constant monitors in a variable so the code stays valid");
    register("SetVarDefinitions", "Decides where each variable is declared");
    register("UpdateAssignments", "Turns x = x + 1 into x += 1, ++x and similar");
    register("HideEmptyDefault", "Hides switch default cases that do nothing");
    register("QualifyGenericChains", "Adds explicit type arguments where generic calls need them");
    register("CanonicalizeCasts", "Removes casts that are repeated or have no effect");
    register("ReplaceContinues", "Replaces continue with break where both do the same");
    register("MarkOddities", "Marks what can't be written as valid Java, such as leftover monitors");

    // Class level
    register("MethodsDecompiled", "Every method of the class has been decompiled");
    register("LanguageRootProcessing", "Processing by the plugin of the class's language");
    register("AfterProcessingPasses", "Plugin passes that run after the class is processed");
    register("BeforeWritingPasses", "Plugin passes that run before the class is written");
    register("Final", "The class, as it is written");
    register("NestedClassProcessing", "Puts nested, local and anonymous classes where they are declared");
    register("NestedMemberAccess", "Replaces synthetic access$ methods with direct access");
    register("FinalSimplifySwitches", "Recovers switches on enums from the class's switch maps");
    register("FinalPrettifyIfs", "Rewrites ifs into their most readable form");
    register("ExtractInitializers", "Moves field values set in constructors to the field declarations");
    register("HideInitializers", "Hides empty default constructors and static initializers");
    register("ClassReferences14", "Turns Java 1.4 class literal helpers back into X.class");
    register("ClearEnum", "Hides the members the compiler generates for enums");
    register("FixupRecordsAndClashingNames", "Hides generated record members, and renames clashing variables");

    register("toJava", "Writes the output, also doing work such as adding casts and removing breaks and continues");
  }

  private StageDescriptions() {
  }

  /**
   * Registers the description of the stages whose name fully matches the given regex. Later registrations take
   * precedence. Plugins can describe their own passes this way.
   */
  public static synchronized void register(String regex, String description) {
    ENTRIES.add(0, new Entry(Pattern.compile(regex), description));
  }

  public static synchronized @Nullable String describe(String stageName) {
    for (Entry entry : ENTRIES) {
      if (entry.pattern().matcher(stageName).matches()) {
        return entry.description();
      }
    }
    return null;
  }
}
