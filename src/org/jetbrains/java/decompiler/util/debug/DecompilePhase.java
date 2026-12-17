package org.jetbrains.java.decompiler.util.debug;

/**
 * Coarse phases of decompilation, used by {@code toDebugJava} to decide which node data is relevant to display.
 * <p>
 * Data is relevant to a phase if it is not guaranteed to be uniform across all such nodes in that phase, and it may be
 * consumed in this phase or a later one (including {@code toJava}, which is effectively the final phase).
 */
public enum DecompilePhase {
  /** Bytecode parsing and control flow graph processing, before any statements exist. */
  CONTROL_FLOW("Control flow graph"),
  /** Statement graph parsing and finally processing. Basic blocks still contain raw instructions. */
  STRUCTURING("Structuring"),
  /** Expression creation from the stack, SSA construction and stack variable simplification. */
  EXPRESSION_BUILDING("Expression building"),
  /** The main processing loop (loops, labels, ifs, switches, try statements...). */
  MAIN_LOOP("Main loop"),
  /** Post processing after the main loop, including variable definitions. */
  POST_PROCESSING("Post processing"),
  /** Class-wide processing that happens after all methods have been decompiled. */
  CLASS_PROCESSING("Class processing"),
  /** The final state, as read by {@code toJava}. */
  WRITING("Writing");

  public final String displayName;

  DecompilePhase(String displayName) {
    this.displayName = displayName;
  }

  public boolean isBefore(DecompilePhase other) {
    return this.ordinal() < other.ordinal();
  }

  public boolean isAtLeast(DecompilePhase other) {
    return this.ordinal() >= other.ordinal();
  }

  public boolean hasExprents() {
    return isAtLeast(EXPRESSION_BUILDING);
  }

  /** Whether variable versions may be non-zero (SSA/SSAU forms are built in these phases). */
  public boolean hasVarVersions() {
    return this == EXPRESSION_BUILDING || this == MAIN_LOOP;
  }
}
