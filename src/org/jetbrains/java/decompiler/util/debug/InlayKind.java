package org.jetbrains.java.decompiler.util.debug;

/**
 * Categories of inlay hints. Each kind is rendered with its own color.
 */
public enum InlayKind {
  /** Node identifiers. */
  ID,
  /** SSA/SSAU variable versions. */
  SSA,
  /** Type information not visible in the text. */
  TYPE,
  /** Control flow information: edges, labels, explicit/labeled flags. */
  FLOW,
  /** Boolean flags (stack variable, phantom, negated, copied...). */
  FLAG,
  /** Other metadata (invocation types, boxing, constant types...). */
  META
}
