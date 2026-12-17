/*
 * Copyright 2000-2017 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */
package org.jetbrains.java.decompiler.modules.decompiler.exps;

import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.modules.decompiler.ExprProcessor;
import org.jetbrains.java.decompiler.struct.StructClass;
import org.jetbrains.java.decompiler.struct.StructMethod;
import org.jetbrains.java.decompiler.util.InterpreterUtil;
import org.jetbrains.java.decompiler.util.TextBuffer;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import org.jetbrains.java.decompiler.util.debug.DebugJava;
import org.jetbrains.java.decompiler.util.debug.DebugText;
import org.jetbrains.java.decompiler.util.debug.DecompilePhase;
import org.jetbrains.java.decompiler.util.debug.InlayKind;

public class AnnotationExprent extends Exprent {
  public enum Type {
    NORMAL, MARKER, SINGLE_ELEMENT
  }

  private final String className;
  private final List<String> parNames;
  private final List<? extends Exprent> parValues;
  private boolean didWriteAlready;

  public AnnotationExprent(String className, List<String> parNames, List<? extends Exprent> parValues) {
    super(Exprent.Type.ANNOTATION);
    this.className = className;
    this.parNames = parNames;
    this.parValues = parValues;
  }

  @Override
  protected List<Exprent> getAllExprents(List<Exprent> list) {
    list.addAll(this.parValues);

    return list;
  }

  @Override
  public Exprent copy() {
    List<Exprent> exps = new ArrayList<>();
    for (Exprent v : this.parValues) {
      exps.add(v.copy());
    }

    return markCopy(new AnnotationExprent(className, parNames, exps));
  }


  @Override
  public DebugText toDebugJava(DecompilePhase phase) {
    DebugText text = DebugText.forExprent(this);
    text.text("@").text(DebugJava.simpleClassName(className));
    if (!parNames.isEmpty()) {
      text.text("(");
      List<DebugText> items = new ArrayList<>();
      for (int i = 0; i < parNames.size(); i++) {
        DebugText pair = DebugText.forOther("ann" + id + "/" + parNames.get(i), DebugText.NodeKind.OTHER, "AnnotationParameter");
        pair.text(parNames.get(i)).text(" = ");
        pair.expr(i < parValues.size() ? parValues.get(i) : null, phase);
        items.add(pair);
      }
      text.list(items, ", ", "", false, 0);
      text.text(")");
    }
    return text;
  }

  @Override
  public TextBuffer toJava(int indent) {
    TextBuffer buffer = new TextBuffer();

    buffer.append('@');
    buffer.appendAllClasses(DecompilerContext.getImportCollector().getShortName(ExprProcessor.buildJavaClassName(className)), className);

    Type type = getAnnotationType();

    if (type != Type.MARKER) {
      buffer.append('(');
      buffer.pushNewlineGroup(indent, 1);
      buffer.appendPossibleNewline();
      for (int i = 0; i < parNames.size(); i++) {
        if (type != Type.SINGLE_ELEMENT) {
          String name = parNames.get(i);

          // make sure the attribute name ends up as a token
          StructClass structClass = DecompilerContext.getStructContext().getClass(className);
          if (structClass != null) {
            Optional<StructMethod> method = structClass.getMethods().stream().filter(m -> m.getName().equals(name)).findAny();
            if (method.isPresent()) {
              buffer.appendMethod(name, false, className, name, method.get().getDescriptor());
            } else {
              buffer.appendMethod(name, false, className, name, "()" + parValues.get(i).getExprType());
            }
          } else {
            buffer.appendMethod(name, false, className, name, "()" + parValues.get(i).getExprType());
          }

          buffer.append(" = ");
        }

        Exprent parValue = parValues.get(i);

        if (isArrayValue(parValue) && ((NewExprent) parValue).getLstArrayElements().size() == 1 && !isArrayValue(((NewExprent) parValue).getLstArrayElements().get(0))) {
          buffer.append(((NewExprent) parValue).getLstArrayElements().get(0).toJava(indent));
        } else {
          buffer.append(parValue.toJava(indent));
        }

        if (i < parNames.size() - 1) {
          buffer.append(",");
          buffer.appendPossibleNewline(" ");
        } else {
          buffer.appendPossibleNewline("", true);
        }
      }
      buffer.append(')');
      buffer.popNewlineGroup();
    }

    return buffer;
  }

  private static boolean isArrayValue(Exprent parValue) {
    return parValue instanceof NewExprent newExpr && newExpr.isDirectArrayInit();
  }

  public String getClassName() {
    return className;
  }

  public Type getAnnotationType() {
    if (parNames.isEmpty()) {
      return Type.MARKER;
    }
    else if (parNames.size() == 1 && "value".equals(parNames.get(0))) {
      return Type.SINGLE_ELEMENT;
    }
    else {
      return Type.NORMAL;
    }
  }

  @Override
  public boolean equals(Object o) {
    if (o == this) return true;
    if (!(o instanceof AnnotationExprent)) return false;

    AnnotationExprent ann = (AnnotationExprent)o;
    return className.equals(ann.className) &&
           InterpreterUtil.equalLists(parNames, ann.parNames) &&
           InterpreterUtil.equalLists(parValues, ann.parValues);
  }

  public List<String> getParNames() {
    return parNames;
  }

  public List<? extends Exprent> getParValues() {
    return parValues;
  }

  public boolean didWriteAlready() {
    return didWriteAlready;
  }

  public void setDidWriteAlready(boolean didWriteAlready) {
    this.didWriteAlready = didWriteAlready;
  }

  @Override
  public void getBytecodeRange(BitSet values) {
    measureBytecode(values, parValues);
    measureBytecode(values);
  }
}