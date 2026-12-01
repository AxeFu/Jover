package ru.axefu.jover.annotation.processor;

import com.sun.source.util.Trees;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Symtab;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.comp.Attr;
import com.sun.tools.javac.comp.AttrContext;
import com.sun.tools.javac.comp.Enter;
import com.sun.tools.javac.comp.Env;
import com.sun.tools.javac.comp.Operators;
import com.sun.tools.javac.comp.Resolve;
import com.sun.tools.javac.processing.JavacProcessingEnvironment;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.tree.TreeTranslator;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.JCDiagnostic;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.Log;
import com.sun.tools.javac.util.Name;
import com.sun.tools.javac.util.Names;

import javax.annotation.processing.*;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.tools.JavaFileObject;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import static com.sun.tools.javac.tree.JCTree.*;

@SupportedAnnotationTypes("*")
public class OperatorProcessor extends AbstractProcessor {
    private Trees trees;
    private TreeMaker make;
    private Names names;
    private Types types;
    private Symtab syms;
    private Attr attr;
    private Log log;
    private Enter enter;
    private Resolve resolve;
    private Operators operators;
    private Method resolveBinary, resolveUnary;
    private final Set<Symbol.ClassSymbol> processed = identitySet();
    private final Set<JCTree> repaired = identitySet();

    private static <T> Set<T> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    @Override
    public synchronized void init(ProcessingEnvironment processingEnv) {
        super.init(processingEnv);
        ProcessingEnvironment env = jbUnwrap(ProcessingEnvironment.class, processingEnv);
        trees = Trees.instance(env);
        Context context = ((JavacProcessingEnvironment) env).getContext();
        make = TreeMaker.instance(context);
        names = Names.instance(context);
        types = Types.instance(context);
        syms = Symtab.instance(context);
        attr = Attr.instance(context);
        log = Log.instance(context);
        enter = Enter.instance(context);
        resolve = Resolve.instance(context);
        operators = Operators.instance(context);
        try {
            // Native Java operators only; no second attribution.
            resolveBinary = Operators.class.getDeclaredMethod("resolveBinary",
                    JCDiagnostic.DiagnosticPosition.class, Tag.class, Type.class, Type.class);
            resolveUnary = Operators.class.getDeclaredMethod("resolveUnary",
                    JCDiagnostic.DiagnosticPosition.class, Tag.class, Type.class);
            resolveBinary.setAccessible(true);
            resolveUnary.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("JDK 21 required; add -J--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED", e);
        }
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (roundEnv.processingOver()) return false;
        var roots = new ArrayList<Symbol.ClassSymbol>();
        for (Element element : roundEnv.getRootElements()) {
            if (element instanceof Symbol.ClassSymbol symbol && !processed.contains(symbol)
                    && trees.getTree(element) instanceof JCClassDecl) {
                roots.add(symbol);
            }
        }
        if (roots.isEmpty()) return false;
        repaired.clear();
        Log.DeferredDiagnosticHandler handler = new Log.DeferredDiagnosticHandler(log);
        try {
            for (var root : roots) attribClass(root);
        } finally {
            log.popDiagnosticHandler(handler);
        }
        for (var root : roots) {
            if (!processed.add(root)) continue;
            JCClassDecl tree = (JCClassDecl) trees.getTree(root);
            JavaFileObject previous = log.useSource(root.sourcefile);
            try {
                tree.accept(new Translator(enter.getEnv(root)));
            } finally {
                log.useSource(previous);
            }
        }
        handler.reportDeferredDiagnostics(d -> !isRepairedDiagnostic(d));
        repaired.clear();
        return false; // Do not claim other processors' annotations.
    }

    private void attribClass(Symbol.ClassSymbol symbol) {
        attr.attribClass((JCTree) trees.getTree(symbol), symbol);
    }

    private boolean isRepairedDiagnostic(JCDiagnostic d) {
        var pos = d.getDiagnosticPosition();
        if (pos == null || !repaired.contains(pos.getTree())) return false;
        String code = d.getCode();
        return code.startsWith("compiler.err.operator.cant.be.applied")
                || code.startsWith("compiler.err.cant.resolve")
                || code.startsWith("compiler.err.cant.apply.symbol")
                || code.equals("compiler.err.ref.ambiguous");
    }

    private static boolean valid(Type type) {
        return type != null && !type.isErroneous() && !type.hasTag(TypeTag.NONE)
                && !type.hasTag(TypeTag.UNKNOWN) && !type.hasTag(TypeTag.VOID);
    }

    private static Type typeOf(JCExpression expression) {
        return expression == null ? null : expression.type;
    }

    private boolean resolved(Symbol.OperatorSymbol op) {
        return op != null && op != operators.noOpSymbol && op.type != null
                && op.type.hasTag(TypeTag.METHOD);
    }

    private Symbol.OperatorSymbol nativeOperator(JCTree tree, Tag tag, Type left, Type right) {
        // Operators emits a diagnostic when no built-in operator matches.
        Log.DiscardDiagnosticHandler handler = new Log.DiscardDiagnosticHandler(log);
        try {
            return (Symbol.OperatorSymbol) (right == null
                    ? resolveUnary.invoke(operators, tree, tag, left)
                    : resolveBinary.invoke(operators, tree, tag, left, right));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot resolve native operator", e);
        } finally {
            log.popDiagnosticHandler(handler);
        }
    }

    private static String getMethodName(Tag operation) {
        return switch (operation) {
            case PLUS_ASG, PLUS -> "add";
            case MINUS_ASG, MINUS -> "subtract";
            case MUL_ASG, MUL -> "multiply";
            case DIV_ASG, DIV -> "divide";
            default -> "";
        };
    }

    private record Candidate(Symbol.MethodSymbol symbol, Type type) {}

    private Candidate findMethod(Env<AttrContext> env, Type receiver, Name name,
                                 List<Type> arguments, boolean instanceOnly, boolean staticOnly) {
        if (env == null || !valid(receiver) || receiver.isPrimitive()) return null;
        for (Type arg : arguments) if (!valid(arg)) return null;
        var strict = new ArrayList<Candidate>();
        var loose = new ArrayList<Candidate>();
        var scope = name == names.init ? receiver.tsym.members() : types.membersClosure(receiver, false);
        for (Symbol symbol : scope.getSymbolsByName(name)) {
            if (!(symbol instanceof Symbol.MethodSymbol method)) continue;
            if ((method.flags() & (Flags.BRIDGE | Flags.SYNTHETIC)) != 0) continue;
            if (instanceOnly && method.isStatic() || staticOnly && !method.isStatic()) continue;
            if (!resolve.isAccessible(env, receiver, method)) continue;
            Type mt = types.memberType(receiver, method);
            if (mt.getParameterTypes().size() != arguments.size()) {
                continue;
            }
            if (!mt.hasTag(TypeTag.METHOD)) return null;
            boolean strictMatch = true, looseMatch = true;
            List<Type> params = mt.getParameterTypes();
            List<Type> args = arguments;
            while (args.nonEmpty()) {
                strictMatch &= types.isSubtypeUnchecked(args.head, params.head);
                looseMatch &= types.isConvertible(args.head, params.head);
                args = args.tail;
                params = params.tail;
            }
            if (strictMatch) strict.add(new Candidate(method, mt));
            else if (looseMatch) loose.add(new Candidate(method, mt));
        }
        var candidates = strict.isEmpty() ? loose : strict;
        Candidate best = null;
        for (Candidate candidate : candidates) {
            boolean maximal = true;
            for (Candidate other : candidates) {
                if (candidate == other) continue;
                if (moreSpecific(receiver, other, candidate)) { maximal = false; break; }
            }
            if (maximal) {
                if (best != null && best.symbol != candidate.symbol) return null;
                best = candidate;
            }
        }
        return best;
    }

    private boolean moreSpecific(Type receiver, Candidate a, Candidate b) {
        List<Type> ap = a.type.getParameterTypes(), bp = b.type.getParameterTypes();
        if (types.isSameTypes(ap, bp)) {
            return a.symbol.overrides(b.symbol, receiver.tsym, types, true)
                    && !b.symbol.overrides(a.symbol, receiver.tsym, types, true);
        }
        return types.isSubtypes(ap, bp) && !types.isSubtypes(bp, ap);
    }

    private JCMethodInvocation createMethod(Env<AttrContext> env, int pos, JCExpression lhs,
                                            String name, JCExpression rhs) {
        if (name.isEmpty() || !valid(lhs.type) || !valid(rhs.type) || lhs.type.isPrimitive()) return null;
        Candidate method = findMethod(env, lhs.type, names.fromString(name), List.of(rhs.type), true, false);
        if (method == null || !valid(method.type.getReturnType())) return null;
        JCFieldAccess select = make.at(pos).Select(lhs, method.symbol);
        select.type = method.type;
        JCMethodInvocation call = make.at(pos).Apply(List.nil(), select, List.of(rhs));
        call.type = types.capture(method.type.getReturnType());
        return call;
    }

    private final class Translator extends TreeTranslator {
        private Env<AttrContext> env;
        private Symbol.MethodSymbol currentMethod;
        private Type returnType;
        private final Set<Symbol.VarSymbol> inferred = identitySet();

        Translator(Env<AttrContext> env) { this.env = env; }

        private void error(JCTree tree, String message) {
            log.rawError(tree.pos, "JOver: " + message);
        }

        @Override public void visitClassDef(JCClassDecl tree) {
            Env<AttrContext> old = env;
            Symbol.MethodSymbol oldMethod = currentMethod;
            Type oldReturn = returnType;
            currentMethod = null;
            returnType = null;
            if (tree.sym != null) {
                env = enter.getEnv(tree.sym);
                if (env == null) env = old;
                processed.add(tree.sym);
            }
            try { super.visitClassDef(tree); } finally {
                env = old; currentMethod = oldMethod; returnType = oldReturn;
            }
        }

        @Override public void visitMethodDef(JCMethodDecl tree) {
            var old = currentMethod;
            Type oldReturn = returnType;
            currentMethod = tree.sym;
            returnType = tree.sym == null ? null : tree.sym.getReturnType();
            try { super.visitMethodDef(tree); } finally { currentMethod = old; returnType = oldReturn; }
        }

        @Override public void visitParens(JCParens tree) {
            Type oldType = tree.expr.type;
            super.visitParens(tree);
            if (oldType != tree.expr.type) tree.type = tree.expr.type;
        }

        @Override public void visitBinary(JCBinary tree) {
            Type left = tree.lhs.type, right = tree.rhs.type;
            super.visitBinary(tree);
            boolean changed = left != tree.lhs.type || right != tree.rhs.type;
            if (!changed && resolved(tree.operator)) return;
            if (!valid(tree.lhs.type) || !valid(tree.rhs.type)) return;
            var op = nativeOperator(tree, tree.getTag(), tree.lhs.type, tree.rhs.type);
            if (resolved(op)) {
                tree.operator = op;
                tree.type = op.type.getReturnType();
                repaired.add(tree);
                return;
            }
            var call = createMethod(env, tree.pos, tree.lhs, getMethodName(tree.getTag()), tree.rhs);
            if (call != null) {
                repaired.add(tree);
                result = call;
            } else if (changed) error(tree, "no applicable operator " + tree.getTag());
        }

        @Override public void visitUnary(JCUnary tree) {
            Type old = tree.arg.type;
            super.visitUnary(tree);
            if (old == tree.arg.type || !valid(tree.arg.type)) return;
            var op = nativeOperator(tree, tree.getTag(), tree.arg.type, null);
            if (!resolved(op)) { error(tree, "invalid unary operator"); return; }
            tree.operator = op;
            if (tree.getTag().isIncOrDecUnaryOp()) {
                Symbol symbol = TreeInfo.symbol(TreeInfo.skipParens(tree.arg));
                if (!(symbol instanceof Symbol.VarSymbol)
                        && !(TreeInfo.skipParens(tree.arg) instanceof JCArrayAccess)) {
                    error(tree, "increment/decrement requires a variable"); return;
                }
                tree.type = tree.arg.type;
            } else tree.type = op.type.getReturnType();
            repaired.add(tree);
        }

        @Override public void visitAssignop(JCAssignOp tree) {
            Type left = tree.lhs.type, right = tree.rhs.type;
            super.visitAssignop(tree);
            boolean changed = left != tree.lhs.type || right != tree.rhs.type;
            if (!changed && resolved(tree.operator)) return;
            if (!valid(tree.lhs.type) || !valid(tree.rhs.type)) return;
            var op = nativeOperator(tree, tree.getTag().noAssignOp(), tree.lhs.type, tree.rhs.type);
            if (resolved(op) && types.isCastable(op.type.getReturnType(), tree.lhs.type)) {
                tree.operator = op;
                tree.type = tree.lhs.type;
                repaired.add(tree);
                return;
            }
            var call = createMethod(env, tree.pos, tree.lhs, getMethodName(tree.getTag()), tree.rhs);
            if (call == null) { if (changed) error(tree, "no applicable compound operator"); return; }
            JCExpression target = TreeInfo.skipParens(tree.lhs);
            Symbol sym = TreeInfo.symbol(target);
            if (!(sym instanceof Symbol.VarSymbol variable) || (variable.flags() & Flags.FINAL) != 0) {
                error(tree, "compound assignment requires a non-final variable"); return;
            }
            // A stable receiver is essential: x = x.add(y) must not evaluate x's receiver twice.
            if (!(target instanceof JCIdent) && !(target instanceof JCFieldAccess field
                    && TreeInfo.skipParens(field.selected) instanceof JCIdent id
                    && (id.name == names._this || id.name == names._super))) {
                error(tree, "complex compound assignment target is not supported"); return;
            }
            if (!types.isAssignable(call.type, tree.lhs.type)) {
                error(tree, "operator result is not assignable to the left operand"); return;
            }
            JCAssign assign = make.at(tree.pos).Assign(tree.lhs, call);
            assign.type = tree.lhs.type;
            repaired.add(tree);
            result = assign;
        }

        @Override public void visitVarDef(JCVariableDecl tree) {
            Type old = typeOf(tree.init);
            super.visitVarDef(tree);
            if (old == typeOf(tree.init) || !valid(typeOf(tree.init)) || tree.sym == null) return;
            if (tree.declaredUsingVar()) {
                Type newType = tree.init.type.baseType();
                newType = types.upward(newType, types.captures(newType));
                tree.sym.type = tree.type = newType;
                tree.vartype = make.at(tree.pos).Type(newType);
                inferred.add(tree.sym);
            } else if (!types.isAssignable(tree.init.type, tree.sym.type)) {
                error(tree, "initializer is not assignable to " + tree.sym.type);
            }
        }

        @Override public void visitIdent(JCIdent tree) {
            super.visitIdent(tree);
            if (tree.sym instanceof Symbol.VarSymbol v && inferred.contains(v)) tree.type = v.type;
        }

        @Override public void visitAssign(JCAssign tree) {
            Type left = tree.lhs.type, right = tree.rhs.type;
            super.visitAssign(tree);
            if (left == tree.lhs.type && right == tree.rhs.type) return;
            if (valid(tree.lhs.type) && valid(tree.rhs.type)) {
                if (!types.isAssignable(tree.rhs.type, tree.lhs.type)) error(tree, "incompatible assignment");
                else tree.type = tree.lhs.type;
            }
        }

        @Override public void visitReturn(JCReturn tree) {
            Type old = typeOf(tree.expr);
            super.visitReturn(tree);
            if (old != typeOf(tree.expr) && valid(typeOf(tree.expr)) && returnType != null
                    && !types.isAssignable(tree.expr.type, returnType)) {
                error(tree, "incompatible return type");
            }
        }

        @Override public void visitSelect(JCFieldAccess tree) {
            Type old = tree.selected.type;
            super.visitSelect(tree);
            if (old == tree.selected.type || !valid(tree.selected.type)) return;
            Type receiver = tree.selected.type;
            if (receiver.hasTag(TypeTag.ARRAY) && tree.name == names.length) {
                tree.sym = syms.lengthVar;
                tree.type = syms.intType;
                repaired.add(tree);
                return;
            }
            Symbol.VarSymbol best = null;
            for (Symbol symbol : types.membersClosure(receiver, false).getSymbolsByName(tree.name)) {
                if (!(symbol instanceof Symbol.VarSymbol field) || !resolve.isAccessible(env, receiver, field)) continue;
                if (best == null || types.isSubtype(field.owner.type, best.owner.type)) best = field;
                else if (!types.isSubtype(best.owner.type, field.owner.type)) {
                    error(tree, "ambiguous field " + tree.name); return;
                }
            }
            if (best == null) { error(tree, "cannot resolve field " + tree.name); return; }
            tree.sym = best;
            tree.type = types.memberType(receiver, best);
            repaired.add(tree);
        }

        @Override public void visitIndexed(JCArrayAccess tree) {
            Type array = tree.indexed.type, index = tree.index.type;
            super.visitIndexed(tree);
            if (array == tree.indexed.type && index == tree.index.type) return;
            if (!(tree.indexed.type instanceof Type.ArrayType a) || !valid(tree.index.type)
                    || !types.isConvertible(tree.index.type, syms.intType)) {
                error(tree, "invalid array access"); return;
            }
            tree.type = a.elemtype;
            repaired.add(tree);
        }

        @Override public void visitApply(JCMethodInvocation tree) {
            Type oldReceiver = tree.meth instanceof JCFieldAccess f ? f.selected.type : null;
            var oldArgs = tree.args.map(arg -> arg.type);
            if (tree.meth instanceof JCFieldAccess f) f.selected = translate(f.selected);
            else tree.meth = translate(tree.meth);
            tree.typeargs = translate(tree.typeargs);
            tree.args = translate(tree.args);
            result = tree;
            Type receiver = tree.meth instanceof JCFieldAccess f ? f.selected.type : null;
            boolean changed = oldReceiver != receiver;
            List<Type> args = tree.args.map(arg -> arg.type);
            if (!changed && !argumentsChanged(oldArgs, tree.args)) return;
            if (tree.typeargs.nonEmpty()) { error(tree, "explicit generic invocation after rewrite is unsupported"); return; }
            Name name;
            boolean staticOnly = false;
            if (tree.meth instanceof JCFieldAccess f) {
                name = f.name;
                staticOnly = TreeInfo.isStaticSelector(f.selected, names);
            } else if (tree.meth instanceof JCIdent id) {
                name = id.name;
                receiver = env.enclClass.sym.type;
                staticOnly = currentMethod != null && currentMethod.isStatic();
            } else { error(tree, "unsupported invocation"); return; }
            if (name == names._this || name == names._super) { error(tree, "constructor invocation after rewrite is unsupported"); return; }
            Candidate candidate = findMethod(env, receiver, name, args, false, staticOnly);
            if (candidate == null) { error(tree, "cannot resolve method " + name); return; }
            if (tree.meth instanceof JCFieldAccess f) f.sym = candidate.symbol;
            else ((JCIdent) tree.meth).sym = candidate.symbol;
            tree.meth.type = candidate.type;
            tree.type = types.capture(candidate.type.getReturnType());
            tree.varargsElement = null;
            repaired.add(tree.meth);
            repaired.add(tree);
        }

        private boolean argumentsChanged(List<Type> before, List<JCExpression> after) {
            for (JCExpression arg : after) {
                if (before.head != arg.type) return true;
                before = before.tail;
            }
            return false;
        }

        @Override public void visitNewClass(JCNewClass tree) {
            List<Type> oldArgs = tree.args.map(arg -> arg.type);
            Type oldEncl = typeOf(tree.encl);
            super.visitNewClass(tree);
            if (!argumentsChanged(oldArgs, tree.args) && oldEncl == typeOf(tree.encl)) return;
            if (oldEncl != typeOf(tree.encl) || tree.def != null || TreeInfo.isDiamond(tree.clazz)
                    || tree.typeargs.nonEmpty() || !valid(tree.clazz.type)) {
                error(tree, "complex constructor invocation after rewrite is unsupported"); return;
            }
            Candidate candidate = findMethod(env, tree.clazz.type, names.init,
                    tree.args.map(arg -> arg.type), true, false);
            if (candidate == null) { error(tree, "cannot resolve constructor"); return; }
            tree.constructor = candidate.symbol;
            tree.constructorType = candidate.type;
            tree.varargsElement = null;
            tree.type = tree.clazz.type;
            repaired.add(tree);
        }

        @Override public void visitNewArray(JCNewArray tree) {
            List<Type> oldDims = tree.dims.map(arg -> arg.type);
            List<Type> oldElems = tree.elems == null ? List.nil() : tree.elems.map(arg -> arg.type);
            super.visitNewArray(tree);
            if (argumentsChanged(oldDims, tree.dims)) {
                for (JCExpression dim : tree.dims) {
                    if (!valid(dim.type) || !types.isConvertible(dim.type, syms.intType)) {
                        error(tree, "invalid array dimension"); return;
                    }
                }
            }
            if (tree.elems != null && argumentsChanged(oldElems, tree.elems)) {
                if (!(tree.type instanceof Type.ArrayType array)) {
                    error(tree, "cannot resolve array initializer"); return;
                }
                for (JCExpression elem : tree.elems) {
                    if (!valid(elem.type) || !types.isAssignable(elem.type, array.elemtype)) {
                        error(elem, "invalid array element type"); return;
                    }
                }
            }
        }

        @Override public void visitTypeCast(JCTypeCast tree) {
            Type old = tree.expr.type;
            super.visitTypeCast(tree);
            if (old != tree.expr.type && valid(tree.expr.type) && valid(tree.clazz.type)) {
                if (!types.isCastable(tree.expr.type, tree.clazz.type)) error(tree, "invalid cast");
                else tree.type = tree.clazz.type;
            }
        }

        @Override public void visitLambda(JCLambda tree) {
            Type old = returnType;
            Type oldBody = tree.body.type;
            if (valid(tree.target) && types.isFunctionalInterface(tree.target)) {
                returnType = types.findDescriptorType(tree.target).getReturnType();
            } else returnType = null;
            try {
                super.visitLambda(tree);
                if (tree.body instanceof JCExpression expr && oldBody != expr.type
                        && returnType != null && !returnType.hasTag(TypeTag.VOID)
                        && valid(expr.type) && !types.isAssignable(expr.type, returnType)) {
                    error(tree, "incompatible lambda return type");
                }
            } finally { returnType = old; }
        }

        private void checkCondition(JCExpression condition, Type old) {
            if (condition != null && old != condition.type && valid(condition.type)
                    && !types.isConvertible(condition.type, syms.booleanType)) {
                error(condition, "condition must be boolean");
            }
        }

        @Override public void visitIf(JCIf tree) {
            Type old = tree.cond.type;
            super.visitIf(tree);
            checkCondition(tree.cond, old);
        }

        @Override public void visitWhileLoop(JCWhileLoop tree) {
            Type old = tree.cond.type;
            super.visitWhileLoop(tree);
            checkCondition(tree.cond, old);
        }

        @Override public void visitDoLoop(JCDoWhileLoop tree) {
            Type old = tree.cond.type;
            super.visitDoLoop(tree);
            checkCondition(tree.cond, old);
        }

        @Override public void visitForLoop(JCForLoop tree) {
            Type old = typeOf(tree.cond);
            super.visitForLoop(tree);
            checkCondition(tree.cond, old);
        }

        @Override public void visitConditional(JCConditional tree) {
            Type cond = tree.cond.type, yes = tree.truepart.type, no = tree.falsepart.type;
            super.visitConditional(tree);
            if (cond != tree.cond.type && (!valid(tree.cond.type) || !types.isConvertible(tree.cond.type, syms.booleanType))) {
                error(tree, "conditional requires a boolean condition");
            }
            if (yes == tree.truepart.type && no == tree.falsepart.type) return;
            if (valid(tree.truepart.type) && valid(tree.falsepart.type)
                    && types.isSameType(tree.truepart.type, tree.falsepart.type)) {
                tree.type = tree.truepart.type.baseType();
            } else error(tree, "conditional branches with different rewritten types are unsupported");
        }
    }

    private static <T> T jbUnwrap(Class<? extends T> iface, T wrapper) {
        try {
            Class<?> api = wrapper.getClass().getClassLoader().loadClass("org.jetbrains.jps.javac.APIWrappers");
            Method unwrap = api.getDeclaredMethod("unwrap", Class.class, Object.class);
            T unwrapped = iface.cast(unwrap.invoke(null, iface, wrapper));
            if (unwrapped != null) return unwrapped;
        } catch (ReflectiveOperationException | LinkageError ignored) {}
        return wrapper;
    }
}