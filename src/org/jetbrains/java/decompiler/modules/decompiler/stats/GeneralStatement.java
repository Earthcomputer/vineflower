// Copyright 2000-2018 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package org.jetbrains.java.decompiler.modules.decompiler.stats;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.util.TextBuffer;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jetbrains.java.decompiler.util.debug.DebugJava;
import org.jetbrains.java.decompiler.util.debug.DebugText;
import org.jetbrains.java.decompiler.util.debug.DecompilePhase;
import org.jetbrains.java.decompiler.util.debug.InlayKind;


public final class GeneralStatement extends Statement {
  private boolean placeholder;

  // *****************************************************************************
  // constructors
  // *****************************************************************************

  public GeneralStatement(Statement head, Collection<? extends Statement> statements, @Nullable Statement post) {

    super(StatementType.GENERAL);

    first = head;
    stats.addWithKey(head, head.id);

    Set<Statement> set = new LinkedHashSet<>(statements);
    set.remove(head);

    for (Statement st : set) {
      stats.addWithKey(st, st.id);
    }

    this.post = post;
  }

  // *****************************************************************************
  // public methods
  // *****************************************************************************


  @Override
  protected void appendDebugBody(DebugText text, DecompilePhase phase) {
    DebugJava.label(text, this);
    text.text("abstract statement {");
    DebugJava.headerInlays(text, this, phase);
    text.nl();
    text.stats(stats, phase, 1);
    text.text("}").nl();
  }

  @Override
  public TextBuffer toJava(int indent) {
    TextBuffer buf = new TextBuffer();

    if (isLabeled()) {
      buf.appendIndent(indent).append("label").append(this.id).append(":").appendLineSeparator();
    }

    buf.appendIndent(indent).append("abstract statement {").appendLineSeparator();
    for (Statement stat : stats) {
      buf.append(stat.toJava(indent + 1));
    }
    buf.appendIndent(indent).append("}");
    buf.appendLineSeparator();

    return buf;
  }

  public void setPlaceholder(boolean placeholder) {
    this.placeholder = placeholder;
  }

  public boolean isPlaceholder() {
    return placeholder;
  }
}
