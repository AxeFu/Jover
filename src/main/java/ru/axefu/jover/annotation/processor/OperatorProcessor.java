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
import java.util.HashSet;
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
    private final Set<Name> usedNames = new HashSet<Name>();
    private int round, temp;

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
                    usedNames.add(v.name);
                    super.visitVarDef(v);
                }
                @Override public void visitIdent(JCIdent id) {
                    usedNames.add(id.name);
                    super.visitIdent(id);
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
        /*if (changed) {
            try (Writer out = processingEnv.getFiler().createSourceFile("jover.internal.__Round" + (++round)).openWriter()) {
                out.write("// Jover attribution round\n");
            } catch (IOException ex) { throw new IllegalStateException("Cannot schedule Jover attribution round", ex); }
        }*/
        return false;
    }

    private boolean usable(Type t) {
        return t != null && !t.isErroneous() && t.getKind() != TypeKind.NONE && t.getKind() != TypeKind.VOID;
    }
    private boolean receiver(Type t) {
        return usable(t) && (t.getKind() == TypeKind.DECLARED || t.getKind() == TypeKind.TYPEVAR)
                && !t.tsym.getQualifiedName().contentEquals("java.lang.String");
    }
    private boolean hasMethod(Type t, String name, int arity, boolean isStatic) {
        if (!receiver(t)) return false;
        for (Symbol s : types.membersClosure(t, false).getSymbolsByName(names.fromString(name))) {
            if (!(s instanceof Symbol.MethodSymbol) || ((s.flags() & Flags.STATIC) != 0) != isStatic) continue;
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
    private String reverseMethod(Tag op) {
        switch (op) {
            case PLUS: return "radd";
            case MINUS: return "rsubtract";
            case MUL: return "rmultiply";
            case DIV: return "rdivide";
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
        // Temporaries are declared before the surrounding statement, but initialized at the original evaluation point.
        ListBuffer<JCStatement> declarations;
        @Override public void visitBlock(JCBlock tree) {
            ListBuffer<JCStatement> old = declarations;
            ListBuffer<JCStatement> stats = new ListBuffer<JCStatement>();
            for (JCStatement statement : tree.stats) {
                declarations = new ListBuffer<JCStatement>();
                JCStatement translated = translate(statement);
                stats.appendList(declarations.toList());
                stats.append(translated);
            }
            tree.stats = stats.toList();
            declarations = old;
            result = tree;
        }
        @Override public void visitClassDef(JCClassDecl tree) {
            ListBuffer<JCStatement> old = declarations;
            declarations = null;
            super.visitClassDef(tree);
            declarations = old;
        }
        @Override public void visitLambda(JCLambda tree) {
            ListBuffer<JCStatement> old = declarations;
            declarations = null;
            Type returnType = null;
            if (tree.body instanceof JCExpression && usable(tree.target)) {
                try { returnType = tree.getDescriptorType(types).getReturnType(); }
                catch (Types.FunctionDescriptorLookupError ignored) { }
            }
            if (returnType != null) {
                declarations = new ListBuffer<JCStatement>();
                boolean compoundBody = tree.body instanceof JCAssignOp;
                super.visitLambda(tree);
                if (compoundBody && returnType.hasTag(TypeTag.VOID) && tree.body instanceof JCSwitchExpression) {
                    JCSwitchExpression expression = (JCSwitchExpression) tree.body;
                    JCBlock body = (JCBlock) expression.cases.head.body;
                    ListBuffer<JCStatement> stats = new ListBuffer<JCStatement>();
                    for (JCStatement statement : body.stats) {
                        if (statement instanceof JCYield) stats.append(make.Exec(((JCYield) statement).value));
                        else stats.append(statement);
                    }
                    tree.body = make.at(tree.pos).Block(0, declarations.toList().appendList(stats.toList()));
                } else if (!declarations.isEmpty()) {
                    JCExpression expr = (JCExpression) tree.body;
                    JCStatement tail = returnType.hasTag(TypeTag.VOID) ? make.Exec(expr) : make.Return(expr);
                    tree.body = make.at(tree.pos).Block(0, declarations.toList().append(tail));
                }
            } else {
                super.visitLambda(tree);
            }
            declarations = old;
            result = tree;
        }
        @Override public void visitApply(JCMethodInvocation tree) {
            ListBuffer<JCStatement> old = declarations;
            Name called = TreeInfo.name(tree.meth);
            if (called == names._this || called == names._super) declarations = null;
            super.visitApply(tree);
            declarations = old;
        }
        @Override public void visitBinary(JCBinary tree) {
            boolean nativeOp = builtin(tree);
            super.visitBinary(tree);
            String name = method(tree.getTag());
            if (nativeOp || name == null) return;
            if (hasMethod(tree.lhs.type, name, 1, false)) {
                result = call(tree.pos, tree.lhs, name, tree.rhs);
                changed = true;
            } else {
                String reverse = reverseMethod(tree.getTag());
                if (reverse != null && hasMethod(tree.rhs.type, reverse, 2, true) && usable(tree.lhs.type)) {
                    JCExpression owner = make.at(tree.pos).QualIdent(types.erasure(tree.rhs.type).tsym);
                    result = call(tree.pos, owner, reverse, tree.lhs, tree.rhs);
                    changed = true;
                } else if ((tree.hasTag(Tag.PLUS) || tree.hasTag(Tag.MUL))
                        && usable(tree.lhs.type)
                        && hasMethod(tree.rhs.type, name, 1, false)) {
                    result = commutativeCall(tree, name);
                    changed = true;
                }
            }
        }
        private JCExpression commutativeCall(JCBinary tree, String method) {
            // A literal has no evaluation side effects and needs no temporary.
            if (tree.lhs instanceof JCLiteral) {
                return call(tree.pos, tree.rhs, method, tree.lhs);
            }
            // Java evaluates the left operand first. Preserve this even in
            // short-circuit branches, initializers and constructor arguments.
            ListBuffer<JCStatement> local = new ListBuffer<JCStatement>();
            Name left = initializedTemporary(local, null, tree.lhs, tree.pos);
            JCExpression invocation = call(tree.pos, tree.rhs, method, make.Ident(left));
            JCBlock body = make.at(tree.pos).Block(0, local.toList().append(make.Yield(invocation)));
            JCCase branch = make.Case(com.sun.source.tree.CaseTree.CaseKind.RULE,
                    List.<JCCaseLabel>of(make.DefaultCaseLabel()), null, List.<JCStatement>of(body), body);
            return make.SwitchExpression(make.Literal(0), List.of(branch));
        }
        @Override public void visitUnary(JCUnary tree) {
            boolean nativeOp = builtin(tree);
            super.visitUnary(tree);
            if (!nativeOp && tree.hasTag(Tag.NEG) && hasMethod(tree.arg.type, "negate", 0, false)) {
                result = call(tree.pos, tree.arg, "negate");
                changed = true;
            }
        }
        @Override public void visitAssignop(JCAssignOp tree) {
            boolean nativeOp = builtin(tree);
            super.visitAssignop(tree);
            String name = method(tree.getTag());
            if (nativeOp || name == null || !hasMethod(tree.lhs.type, name, 1, false)) return;
            JCExpression target = TreeInfo.skipParens(tree.lhs);
            JCExpression write, read;
            ListBuffer<JCStatement> local = new ListBuffer<JCStatement>();
            boolean scoped = declarations == null;
            if (target instanceof JCIdent) {
                JCIdent id = (JCIdent) target;
                write = id;
                read = make.at(id.pos).Ident(id.name);
            } else if (target instanceof JCFieldAccess) {
                JCFieldAccess f = (JCFieldAccess) target;
                Symbol s = TreeInfo.symbol(f.selected);
                boolean qualifierIsType = s instanceof Symbol.TypeSymbol;
                boolean isSuper = TreeInfo.name(f.selected) == names._super || TreeInfo.name(f.selected) == names._this;
                if (qualifierIsType || isSuper) {
                    write = f;
                    read = make.at(f.pos).Select(f.selected, f.name);
                } else {
                    if (!usable(f.selected.type)) return;
                    scoped |= nonDenotable(f.selected.type);
                    Name receiver;
                    if (scoped) {
                        receiver = initializedTemporary(local, null, f.selected, f.pos);
                        write = make.at(f.pos).Select(make.Ident(receiver), f.name);
                    } else {
                        receiver = temporary(local, f.selected.type, f.pos);
                        write = make.at(f.pos).Select(save(receiver, f.selected, f.pos), f.name);
                    }
                    read = make.at(f.pos).Select(make.Ident(receiver), f.name);
                }
            } else if (target instanceof JCArrayAccess) {
                JCArrayAccess a = (JCArrayAccess) target;
                if (!usable(a.indexed.type) || !usable(a.index.type)) return;
                scoped |= nonDenotable(a.indexed.type);
                Name array, index;
                if (scoped) {
                    array = initializedTemporary(local, null, a.indexed, a.pos);
                    index = initializedTemporary(local, make.TypeIdent(TypeTag.INT), a.index, a.pos);
                    write = make.at(a.pos).Indexed(make.Ident(array), make.Ident(index));
                } else {
                    array = temporary(local, a.indexed.type, a.pos);
                    index = temporary(local, types.unboxedTypeOrType(a.index.type), a.pos);
                    write = make.at(a.pos).Indexed(save(array, a.indexed, a.pos), save(index, a.index, a.pos));
                }
                read = make.at(a.pos).Indexed(make.Ident(array), make.Ident(index));
            } else return;
            JCExpression assignment = make.at(tree.pos).Assign(write, call(tree.pos, read, name, tree.rhs));
            if (local.isEmpty()) {
                result = assignment;
            } else if (!scoped) {
                declarations.appendList(local.toList());
                result = assignment;
            } else {
                // Expression-only contexts (e.g. field initializers) need a local scope.
                JCBlock body = make.at(tree.pos).Block(0, local.toList().append(make.Yield(assignment)));
                JCCase branch = make.Case(com.sun.source.tree.CaseTree.CaseKind.RULE,
                        List.<JCCaseLabel>of(make.DefaultCaseLabel()), null, List.<JCStatement>of(body), body);
                result = make.SwitchExpression(make.Literal(0), List.of(branch));
            }
            changed = true;
        }
        private boolean nonDenotable(Type type) {
            if (type instanceof Type.ArrayType) return nonDenotable(((Type.ArrayType) type).elemtype);
            return type.tsym.isAnonymous() || type.isIntersection() || types.captures(type).nonEmpty();
        }
        private Name freshName() {
            Name n;
            do { n = names.fromString("$jover$temporary$" + (++temp)); } while (!usedNames.add(n));
            return n;
        }
        private Name initializedTemporary(ListBuffer<JCStatement> local, JCExpression type, JCExpression value, int pos) {
            Name n = freshName();
            local.append(make.at(pos).VarDef(make.Modifiers(0), n, type, value));
            return n;
        }
        private Name temporary(ListBuffer<JCStatement> local, Type type, int pos) {
            Name n = freshName();
            local.append(make.at(pos).VarDef(make.Modifiers(0), n, make.Type(type), null));
            return n;
        }
        private JCExpression save(Name n, JCExpression value, int pos) {
            return make.at(pos).Parens(make.Assign(make.Ident(n), value));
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