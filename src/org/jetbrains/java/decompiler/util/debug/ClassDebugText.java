package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.code.CodeConstants;
import org.jetbrains.java.decompiler.main.ClassesProcessor.ClassNode;
import org.jetbrains.java.decompiler.main.rels.ClassWrapper;
import org.jetbrains.java.decompiler.main.rels.MethodWrapper;
import org.jetbrains.java.decompiler.modules.decompiler.exps.Exprent;
import org.jetbrains.java.decompiler.struct.StructField;
import org.jetbrains.java.decompiler.struct.StructMethod;
import org.jetbrains.java.decompiler.struct.gen.MethodDescriptor;
import org.jetbrains.java.decompiler.struct.gen.VarType;
import org.jetbrains.java.decompiler.util.InterpreterUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the debug text of a whole class: fields with their initializers, methods with their statement trees, and
 * nested classes.
 * <p>
 * Statement and exprent ids are only unique within a method, so the nodes of each method are prefixed with the method
 * key. Field initializers are prefixed with the method they're extracted from ({@code <clinit>} for static fields, the
 * first constructor for instance fields), so that the extraction animates as a move.
 */
public final class ClassDebugText {
  private ClassDebugText() {
  }

  /**
   * @param onlyClass  if not null, only this class (and its nested classes) is included
   * @param onlyMethod if not null, only the method with this key ({@code name + ' ' + descriptor}) is included
   */
  public static DebugText of(ClassNode node, DecompilePhase phase, @Nullable String onlyClass, @Nullable String onlyMethod) {
    if (onlyClass != null && !onlyClass.equals(node.classStruct.qualifiedName)) {
      ClassNode target = find(node, onlyClass);
      if (target != null) {
        node = target;
      }
    }
    return classText(node, phase, onlyMethod, onlyClass != null && onlyMethod != null);
  }

  private static @Nullable ClassNode find(ClassNode node, String name) {
    if (node.classStruct.qualifiedName.equals(name)) {
      return node;
    }
    for (ClassNode nested : node.nested) {
      ClassNode res = find(nested, name);
      if (res != null) {
        return res;
      }
    }
    return null;
  }

  public static String methodPrefix(String className, String methodKey) {
    return "m:" + className + "." + methodKey + ":";
  }

  private static DebugText classText(ClassNode node, DecompilePhase phase, @Nullable String onlyMethod, boolean methodOnly) {
    String qualifiedName = node.classStruct.qualifiedName;
    DebugText text = DebugText.forOther("c:" + qualifiedName, DebugText.NodeKind.CLASS, "Class");

    String kind = node.classStruct.hasModifier(CodeConstants.ACC_INTERFACE) ? "interface"
      : node.classStruct.hasModifier(CodeConstants.ACC_ENUM) ? "enum"
      : node.classStruct.getRecordComponents() != null ? "record" : "class";
    text.text(kind + " " + DebugJava.simpleClassName(qualifiedName) + " {");
    text.inlayIf(node.type != ClassNode.Type.ROOT, InlayKind.META, node.type.name().toLowerCase(java.util.Locale.ROOT));
    text.nl();

    ClassWrapper wrapper = node.getWrapper();
    List<DebugText> members = new ArrayList<>();

    if (wrapper == null) {
      DebugText missing = DebugText.forOther("c:" + qualifiedName + "/nowrapper", DebugText.NodeKind.OTHER, "Missing");
      missing.text("<not processed>").nl();
      members.add(missing);
    } else {
      if (!methodOnly) {
        for (StructField field : node.classStruct.getFields()) {
          members.add(fieldText(node, wrapper, field, phase));
        }
      }

      for (MethodWrapper method : wrapper.getMethods()) {
        String key = InterpreterUtil.makeUniqueKey(method.methodStruct.getName(), method.methodStruct.getDescriptor());
        if (onlyMethod != null && !onlyMethod.equals(key)) {
          continue;
        }
        members.add(methodText(node, wrapper, method, key, phase));
      }

      if (!methodOnly) {
        for (ClassNode nested : node.nested) {
          if (nested.type != ClassNode.Type.LAMBDA) {
            members.add(classText(nested, phase, null, false));
          }
        }
      }
    }

    text.list(members, "", "", false, 1);
    text.text("}").nl();
    return text;
  }

  private static DebugText fieldText(ClassNode node, ClassWrapper wrapper, StructField field, DecompilePhase phase) {
    String qualifiedName = node.classStruct.qualifiedName;
    String key = InterpreterUtil.makeUniqueKey(field.getName(), field.getDescriptor());
    DebugText text = DebugText.forOther("f:" + qualifiedName + "." + key, DebugText.NodeKind.FIELD, "Field");

    boolean isStatic = field.hasModifier(CodeConstants.ACC_STATIC);
    if (isStatic) {
      text.text("static ");
    }
    text.text(DebugJava.typeName(new VarType(field.getDescriptor(), false))).text(" ").text(field.getName());

    Exprent initializer = isStatic ? wrapper.getStaticFieldInitializers().getWithKey(key) : wrapper.getDynamicFieldInitializers().getWithKey(key);
    if (initializer != null) {
      String sourceMethod = isStatic ? InterpreterUtil.makeUniqueKey(CodeConstants.CLINIT_NAME, "()V") : firstConstructor(wrapper);
      text.text(" = ");
      DebugText init = sourceMethod == null ? DebugText.of(initializer, phase)
        : DebugText.withKeyPrefix(methodPrefix(qualifiedName, sourceMethod), () -> DebugText.of(initializer, phase));
      text.child(init, 0);
    }
    text.text(";");
    text.inlayIf(wrapper.getHiddenMembers().contains(key), InlayKind.FLAG, "hidden");
    text.nl();
    return text;
  }

  private static @Nullable String firstConstructor(ClassWrapper wrapper) {
    for (MethodWrapper method : wrapper.getMethods()) {
      if (CodeConstants.INIT_NAME.equals(method.methodStruct.getName())) {
        return InterpreterUtil.makeUniqueKey(method.methodStruct.getName(), method.methodStruct.getDescriptor());
      }
    }
    return null;
  }

  private static DebugText methodText(ClassNode node, ClassWrapper wrapper, MethodWrapper method, String key, DecompilePhase phase) {
    String qualifiedName = node.classStruct.qualifiedName;
    String prefix = methodPrefix(qualifiedName, key);
    DebugText text = DebugText.forOther("M:" + qualifiedName + "." + key, DebugText.NodeKind.METHOD, "Method");

    StructMethod mt = method.methodStruct;
    if (mt.hasModifier(CodeConstants.ACC_STATIC)) {
      text.text("static ");
    }
    MethodDescriptor md = MethodDescriptor.parseDescriptor(mt.getDescriptor());
    if (!CodeConstants.INIT_NAME.equals(mt.getName()) && !CodeConstants.CLINIT_NAME.equals(mt.getName())) {
      text.text(DebugJava.typeName(md.ret)).text(" ");
    }
    text.text(mt.getName()).text("(");
    for (int i = 0; i < md.params.length; i++) {
      text.text((i > 0 ? ", " : "") + DebugJava.typeName(md.params[i]));
    }
    text.text(") {");
    text.inlayIf(wrapper.getHiddenMembers().contains(key), InlayKind.FLAG, "hidden");
    text.inlayIf(mt.isSynthetic(), InlayKind.FLAG, "synthetic");
    text.inlayIf(method.decompileError != null, InlayKind.FLAG, "error");
    text.nl();

    if (method.root != null) {
      DebugText body = DebugText.withKeyPrefix(prefix, () -> DebugText.of(method.root, phase));
      text.child(body, 1);
    } else {
      DebugText none = DebugText.forOther(prefix + "nobody", DebugText.NodeKind.OTHER, "NoBody");
      none.text("<no body>").nl();
      text.child(none, 1);
    }
    text.text("}").nl();
    return text;
  }
}
