package ru.axefu.jover.annotation.processor;

import com.sun.source.util.Trees;
import com.sun.tools.javac.code.*;
import com.sun.tools.javac.comp.Attr;
import com.sun.tools.javac.processing.JavacProcessingEnvironment;
import com.sun.tools.javac.tree.*;
import com.sun.tools.javac.util.*;
import javax.annotation.processing.*;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.LinkedHashSet;
import static com.sun.tools.javac.tree.JCTree.*;

@SupportedAnnotationTypes("*")
public class OperatorProcessor extends AbstractProcessor {
    private Trees trees;
    private TreeMaker make;
    private Names names;
    private Types types;
    private Attr attr;
    private Log log;
    private final Set<String> roots = new LinkedHashSet<String>();
    private int round;

    @Override public synchronized void init(ProcessingEnvironment processingEnv) {
        super.init(processingEnv);
        ProcessingEnvironment env = jbUnwrap(ProcessingEnvironment.class, processingEnv);
        trees = Trees.instance(env);
        Context context = ((JavacProcessingEnvironment) env).getContext();
        make = TreeMaker.instance(context);
        names = Names.instance(context);
        types = Types.instance(context);
        attr = Attr.instance(context);
        log = Log.instance(context);
    }
    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }

    @Override public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment env) {
        if (env.processingOver()) return false;
        for (Element e : env.getRootElements()) {
            if (e instanceof TypeElement && trees.getTree(e) instanceof JCClassDecl)
                roots.add(((TypeElement) e).getQualifiedName().toString());
        }
        boolean changed = false;
        for (String root : roots) {
            TypeElement e = processingEnv.getElementUtils().getTypeElement(root);
            if (e == null || !(trees.getTree(e) instanceof JCClassDecl)) continue;
            JCClassDecl tree = (JCClassDecl) trees.getTree(e);
            // Remember inferred declarations before javac synthesizes their type trees.
            java.util.List<JCVariableDecl> inferred = new java.util.ArrayList<JCVariableDecl>();
            tree.accept(new TreeScanner() {
                @Override public void visitVarDef(JCVariableDecl v) {
                    if (v.vartype == null || v.declaredUsingVar()) inferred.add(v);
                    super.visitVarDef(v);
                }
            });
            Log.DiscardDiagnosticHandler handler = new Log.DiscardDiagnosticHandler(log);
            try { attr.attribClass(tree, (Symbol.ClassSymbol) e); }
            finally { log.popDiagnosticHandler(handler); }
            Rewriter rewriter = new Rewriter();
            tree.accept(rewriter);
            for (JCVariableDecl v : inferred) v.vartype = null;
            changed |= rewriter.changed;
        }
        // A new javac round cleans and re-enters the trees, allowing full re-attribution.
        // An empty compilation unit produces no class file.
        if (changed) {
            try (Writer out = processingEnv.getFiler().createSourceFile("jover.internal.__Round" + (++round)).openWriter()) {
                out.write("// Jover attribution round\n");
            } catch (IOException ex) { throw new IllegalStateException("Cannot schedule Jover attribution round", ex); }
        }
        return false;
    }

    private boolean usable(Type t) {
        return t != null && !t.isErroneous() && t.getKind() != TypeKind.NONE && t.getKind() != TypeKind.VOID;
    }
    private boolean receiver(Type t) {
        return usable(t) && (t.getKind() == TypeKind.DECLARED || t.getKind() == TypeKind.TYPEVAR)
                && !t.tsym.getQualifiedName().contentEquals("java.lang.String");
    }
    private boolean hasMethod(Type t, String name, int arity) {
        if (!receiver(t)) return false;
        for (Symbol s : types.membersClosure(t, false).getSymbolsByName(names.fromString(name))) {
            if (!(s instanceof Symbol.MethodSymbol) || (s.flags() & Flags.STATIC) != 0) continue;
            int count = s.type.getParameterTypes().size();
            if (count == arity || ((s.flags() & Flags.VARARGS) != 0 && arity >= count - 1)) return true;
        }
        return false;
    }
    private String method(Tag op) {
        switch (op) {
            case PLUS: case PLUS_ASG: return "add";
            case MINUS: case MINUS_ASG: return "subtract";
            case MUL: case MUL_ASG: return "multiply";
            case DIV: case DIV_ASG: return "divide";
            case NEG: return "negate";
            default: return null;
        }
    }
    private JCMethodInvocation call(int pos, JCExpression lhs, String method, JCExpression... args) {
        return make.at(pos).Apply(List.nil(), make.Select(lhs, names.fromString(method)), List.from(args));
    }
    private boolean builtin(JCOperatorExpression t) {
        return t.operator != null && t.operator.type.getParameterTypes().nonEmpty() && usable(t.type);
    }

    private final class Rewriter extends TreeTranslator {
        boolean changed;
        @Override public void visitBinary(JCBinary tree) {
            boolean nativeOp = builtin(tree);
            super.visitBinary(tree);
            String name = method(tree.getTag());
            if (nativeOp || name == null) return;
            if (hasMethod(tree.lhs.type, name, 1)) {
                result = call(tree.pos, tree.lhs, name, tree.rhs);
                changed = true;
            }
        }
        @Override public void visitUnary(JCUnary tree) {
            boolean nativeOp = builtin(tree);
            super.visitUnary(tree);
            if (!nativeOp && tree.hasTag(Tag.NEG) && hasMethod(tree.arg.type, "negate", 0)) {
                result = call(tree.pos, tree.arg, "negate");
                changed = true;
            }
        }
        @Override public void visitAssignop(JCAssignOp tree) {
            boolean nativeOp = builtin(tree);
            super.visitAssignop(tree);
            String name = method(tree.getTag());
            if (nativeOp || name == null || !hasMethod(tree.lhs.type, name, 1)) return;
            JCExpression target = TreeInfo.skipParens(tree.lhs);
            JCExpression read = copyTarget(target);
            // Do not duplicate a receiver/index with observable evaluation.
            // Complex compound assignments remain invalid Java rather than
            // being silently rewritten with different semantics.
            if (read == null) return;
            result = make.at(tree.pos).Assign(target, call(tree.pos, read, name, tree.rhs));
            changed = true;
        }

        private JCExpression copyTarget(JCExpression target) {
            if (target instanceof JCIdent) {
                JCIdent id = (JCIdent) target;
                return make.at(id.pos).Ident(id.name);
            }
            if (target instanceof JCFieldAccess) {
                JCFieldAccess f = (JCFieldAccess) target;
                if (!stable(f.selected) && !(TreeInfo.symbol(f.selected) instanceof Symbol.TypeSymbol))
                    return null;
                return make.at(f.pos).Select(copy(f.selected), f.name);
            }
            if (target instanceof JCArrayAccess) {
                JCArrayAccess a = (JCArrayAccess) target;
                if (!stable(a.indexed) || !stable(a.index)) return null;
                return make.at(a.pos).Indexed(copy(a.indexed), copy(a.index));
            }
            return null;
        }

        private boolean stable(JCExpression expression) {
            JCExpression e = TreeInfo.skipParens(expression);
            if (e instanceof JCLiteral) return true;
            Name name = TreeInfo.name(e);
            if (name == names._this || name == names._super) return true;
            if (!(e instanceof JCIdent)) return false;
            Symbol s = TreeInfo.symbol(e);
            return s instanceof Symbol.VarSymbol && s.owner != null
                    && s.owner.kind == Kinds.Kind.MTH;
        }

        private JCExpression copy(JCExpression expression) {
            return new TreeCopier<Void>(make).copy(expression);
        }
    }

    private static <T> T jbUnwrap(Class<? extends T> iface, T wrapper) {
        try {
            Class<?> api = wrapper.getClass().getClassLoader().loadClass("org.jetbrains.jps.javac.APIWrappers");
            Method unwrap = api.getDeclaredMethod("unwrap", Class.class, Object.class);
            T unwrapped = iface.cast(unwrap.invoke(null, iface, wrapper));
            return unwrapped == null ? wrapper : unwrapped;
        } catch (ReflectiveOperationException | LinkageError ignored) { return wrapper; }
    }
}