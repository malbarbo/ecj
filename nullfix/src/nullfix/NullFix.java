package nullfix;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import java.util.function.Supplier;

import org.eclipse.jdt.core.compiler.CategorizedProblem;
import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.internal.compiler.ASTVisitor;
import org.eclipse.jdt.internal.compiler.CompilationResult;
import org.eclipse.jdt.internal.compiler.Compiler;
import org.eclipse.jdt.internal.compiler.ICompilerRequestor;
import org.eclipse.jdt.internal.compiler.ast.*;
import org.eclipse.jdt.internal.compiler.batch.Main;
import org.eclipse.jdt.internal.compiler.env.ICompilationUnit;
import org.eclipse.jdt.internal.compiler.impl.CompilerOptions;
import org.eclipse.jdt.internal.compiler.lookup.*;

/**
 * Infers {@code @Nullable} declarations for a source tree compiled under
 * {@code @NonNullByDefault}, by fixed point: each round compiles the tree with ecj's
 * own null analysis, resolves every warning that says "this declaration holds null"
 * to the field / parameter / return that the default made {@code @NonNull}, and
 * writes {@code @Nullable} there. Lines never move: annotations are inserted inline
 * and the import goes on the package line.
 *
 * <p>Usage: {@code NullFix <srcDir> <outDir> <maxRounds> <ecj option>...}
 */
public final class NullFix {

	static final String ANNOT = "@Nullable";
	static final String IMPORT = " import org.eclipse.jdt.annotation.Nullable;";

	static final Map<Integer, String> PROBLEM_NAMES = new HashMap<>();
	static {
		for (Field f : IProblem.class.getFields()) {
			if (f.getType() == int.class && Modifier.isStatic(f.getModifiers())) {
				try {
					PROBLEM_NAMES.putIfAbsent(f.getInt(null), f.getName());
				} catch (IllegalAccessException e) {
					throw new AssertionError(e);
				}
			}
		}
	}

	static String name(int id) {
		return PROBLEM_NAMES.getOrDefault(id, String.valueOf(id));
	}

	/** A declaration's type reference, as the place to write {@code @Nullable}. */
	record Slot(String file, int offset, String text, String kind, String descr, int line) {
		String key() {
			return this.file + ":" + this.offset;
		}
	}

	record Finding(Slot slot, String reason, String site) {}

	record Site(String file, int line, String id, String message) {}

	// ---- per-round state ----
	final Path srcDir;
	final Map<String, String> contents = new HashMap<>();
	final IdentityHashMap<FieldBinding, FieldDeclaration> fieldDecls = new IdentityHashMap<>();
	final IdentityHashMap<Binding, String> declFiles = new IdentityHashMap<>();
	final IdentityHashMap<MethodBinding, AbstractMethodDeclaration> methodDecls = new IdentityHashMap<>();
	final IdentityHashMap<ReferenceBinding, TypeDeclaration> typeDecls = new IdentityHashMap<>();
	final Map<String, Finding> findings = new LinkedHashMap<>();
	final Map<String, Integer> unresolved = new TreeMap<>();
	final Map<String, Integer> signals = new TreeMap<>();
	final List<Site> sites = new ArrayList<>();
	final List<String> misses = new ArrayList<>();
	final Map<String, Integer> ignored = new TreeMap<>();
	String lastMiss;

	// ---- provenance: why each declaration is @Nullable ----
	/** Set while provenance re-walks the value: its misses are not the round's. */
	boolean quiet;
	/** The extra compile over the fixed point, which walks every flow instead of the warnings. */
	boolean edgesMode;
	int round;
	/** Root facts: {@code round, node, fact, site}. */
	final Set<String> facts = new LinkedHashSet<>();
	/** Edges: {@code source node, target node, how}. */
	final Set<String> edges = new LinkedHashSet<>();
	/** Field writes: {@code field node, site, enclosing member, constructor?, value}. */
	final Set<String> writes = new LinkedHashSet<>();
	/** Every flow between declarations, nullable or not: {@code source node, target node}. */
	final Set<String> trustEdges = new LinkedHashSet<>();
	/** An array slot flowing into a declaration: {@code node, element, site}. */
	final Set<String> trustFacts = new LinkedHashSet<>();
	Recv provRecv;
	/** The redundant check's value can come from several declarations: its nullness goes to every one. */
	boolean checkShared;
	/**
	 * A shared check's findings and facts wait for a round that finds nothing else: by then another root may have made
	 * one of its sources nullable and the check is no longer redundant.
	 */
	boolean deferring;
	final Map<String, Finding> deferredFindings = new LinkedHashMap<>();
	final Set<String> deferredFacts = new LinkedHashSet<>();
	/** Static final fields whose initializer is not {@code null}: a shared check never makes them nullable. */
	final Set<String> constants = new HashSet<>();
	List<Loc> provSources;

	/** NULLFIX_SUPPRESS: declarations ({@code file, kind, declaration}) whose root facts are dropped, as if upstream had fixed them. */
	static final Set<String> SUPPRESS = new HashSet<>();
	static {
		String f = System.getenv("NULLFIX_SUPPRESS");
		if (f != null) {
			try {
				SUPPRESS.addAll(Files.readAllLines(Path.of(f)));
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}
	}

	static String baseKind(String kind) {
		return kind.endsWith("<>") ? kind.substring(0, kind.length() - 2) : kind;
	}

	static String baseDescr(String descr) {
		return descr.replaceAll("(\\[\\]|<\\d+>)+$", "");
	}

	/**
	 * NULLFIX_LEVELS (an option of THIS tool, not of the analysed code): every position of a declaration is its own
	 * node ({@code x}, {@code x[]}, {@code x<0>}), and a flow joins the positions at the same relative level.
	 * Unset: a declaration, all its positions together.
	 */
	static final boolean LEVELS = System.getenv("NULLFIX_LEVELS") != null;

	/** A declaration, all its positions together; under {@link #LEVELS} one position. */
	String node(String file, String kind, String descr) {
		return rel(file) + "\t" + baseKind(kind) + "\t" + (LEVELS ? descr : baseDescr(descr));
	}

	/** {@code l}'s position {@code rel} levels below it ({@code "[]"}, {@code "<0>"}, ...). */
	String node(Loc l, String rel) {
		return node(l.file(), l.kind(), l.descr() + rel);
	}

	/** The type {@code rel} levels below {@code t}, or null when {@code t} has no such level. */
	static TypeBinding typeAt(TypeBinding t, String rel) {
		int i = 0;
		while (t != null && i < rel.length()) {
			if (rel.startsWith("[]", i)) {
				t = t instanceof ArrayBinding a ? a.elementsType() : null;
				i += 2;
			} else if (rel.charAt(i) == '<') {
				int j = rel.indexOf('>', i);
				int k = Integer.parseInt(rel.substring(i + 1, j));
				TypeBinding x = t instanceof ParameterizedTypeBinding p && p.arguments != null && k < p.arguments.length ? p.arguments[k] : null;
				t = x instanceof WildcardBinding w ? w.bound : x;
				i = j + 1;
			} else {
				return null;
			}
		}
		return t;
	}

	/** Every level of {@code t} ({@code ""} first), as {@link #typeAt} reads them. */
	static List<String> levels(TypeBinding t) {
		List<String> out = new ArrayList<>();
		levels(t, "", out, 0);
		return out;
	}

	static void levels(TypeBinding t, String rel, List<String> out, int depth) {
		if (t == null || depth > 8) return;
		out.add(rel);
		if (t instanceof ArrayBinding a) levels(a.elementsType(), rel + "[]", out, depth + 1);
		else if (t instanceof ParameterizedTypeBinding p && p.arguments != null)
			for (int k = 0; k < p.arguments.length; k++) {
				TypeBinding x = p.arguments[k];
				levels(x instanceof WildcardBinding w ? w.bound : x, rel + "<" + k + ">", out, depth + 1);
			}
	}

	/** {@code descr} below the longest of {@code tops} that holds it: the level of a position relative to its declaration. */
	static String relLevel(String descr, List<Loc> tops) {
		String best = null;
		for (Loc t : tops)
			if (t != null && descr.startsWith(t.descr()) && (best == null || t.descr().length() > best.length())) best = t.descr();
		return best == null ? "" : descr.substring(best.length());
	}

	String node(Loc l) {
		return node(l.file(), l.kind(), l.descr());
	}

	String node(Slot s) {
		return node(s.file(), s.kind(), s.descr());
	}

	/** {@code @Nullable} anywhere in {@code t}: the top, an array level, a type argument. */
	static boolean nullableAnywhere(TypeBinding t) {
		return nullableAnywhere(t, 0);
	}

	static boolean nullableAnywhere(TypeBinding t, int depth) {
		if (t == null || depth > 8) return false;
		if (nullable(t)) return true;
		if (t instanceof ArrayBinding a) return nullableAnywhere(a.elementsType(), depth + 1);
		if (t instanceof ParameterizedTypeBinding p && p.arguments != null)
			for (TypeBinding x : p.arguments)
				if (nullableAnywhere(argument(x), depth + 1)) return true;
		return false;
	}

	/** The nullable declarations among {@code ls}, walked quietly. */
	List<Loc> nullableSources(Supplier<List<Loc>> ls) {
		boolean q = this.quiet;
		this.quiet = true;
		try {
			List<Loc> out = new ArrayList<>();
			for (Loc l : ls.get())
				if (l != null && nullableAnywhere(l.type())) out.add(l);
			return out;
		} catch (RuntimeException e) {
			return List.of();
		} finally {
			this.quiet = q;
		}
	}

	<T> T quietly(Supplier<T> f) {
		boolean q = this.quiet;
		this.quiet = true;
		try {
			return f.get();
		} finally {
			this.quiet = q;
		}
	}

	void fact(String target, String fact, String site) {
		(this.deferring ? this.deferredFacts : this.facts).add((this.edgesMode ? "final" : String.valueOf(this.round)) + "\t" + target + "\t" + fact + "\t" + site);
	}

	/** {@code s} flows into {@code t}: one edge, or under {@link #LEVELS} one per level nullable on both sides. */
	void flowEdges(Loc s, Loc t, String how) {
		if (!LEVELS) {
			edge(node(s), node(t), how);
			return;
		}
		for (String rel : levels(t.type()))
			if (nullable(typeAt(t.type(), rel)) && nullable(typeAt(s.type(), rel))) edge(node(s, rel), node(t, rel), how);
	}

	void edge(String source, String target, String how) {
		if (!source.equals(target)) this.edges.add(source + "\t" + target + "\t" + how);
	}

	NullFix(Path srcDir) {
		this.srcDir = srcDir;
	}

	String content(String file) {
		return this.contents.computeIfAbsent(file, f -> {
			try {
				return Files.readString(Path.of(f), StandardCharsets.UTF_8);
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});
	}

	int lineOf(String file, int offset) {
		String c = content(file);
		int line = 1;
		for (int i = 0; i < offset && i < c.length(); i++)
			if (c.charAt(i) == '\n') line++;
		return line;
	}

	String rel(String file) {
		return this.srcDir.relativize(Path.of(file)).toString();
	}

	void miss(String why) {
		if (this.quiet) return;
		this.unresolved.merge(why, 1, Integer::sum);
		this.lastMiss = why;
	}

	/**
	 * A position in a declaration's type, where {@code @Nullable} can be written: {@code dim}
	 * counts array levels from the outermost (0 = the whole type); {@code dim == dims()} is the
	 * leaf, whose type arguments are positions too.
	 */
	record Loc(TypeReference tr, TypeBinding type, String file, int limit, String kind, String descr, boolean varargs, int dim) {
		int dims() {
			return this.tr.dimensions();
		}

		boolean leaf() {
			return this.dim >= dims();
		}
	}

	static boolean nullable(TypeBinding t) {
		return t != null && (t.tagBits & TagBits.AnnotationNullable) != 0;
	}

	Loc loc(TypeReference tr, int limit, TypeBinding type, String file, String kind, String descr, boolean varargs) {
		if (tr == null || type == null || file == null) { miss(kind + ":no-type-reference"); return null; }
		if (type.isBaseType()) { miss(kind + ":base-type"); return null; }
		if (tr.dimensions() == 0 && "var".equals(String.valueOf(tr.getLastToken())) && !(type instanceof ReferenceBinding rb && "var".equals(String.valueOf(rb.sourceName)))) {
			miss(kind + ":var");
			return null;
		}
		return new Loc(tr, type, file, limit, kind, descr, varargs, 0);
	}

	/** The array component one level below {@code l}. */
	Loc component(Loc l, boolean quiet) {
		if (l == null) return null;
		if (l.leaf() || !(l.type instanceof ArrayBinding a)) {
			if (!quiet) miss(l.kind() + ":not-array");
			return null;
		}
		return new Loc(l.tr(), a.elementsType(), l.file(), l.limit(), l.kind(), l.descr() + "[]", l.varargs(), l.dim() + 1);
	}

	/** The {@code i}-th type argument of the leaf at {@code l} (a wildcard's bound). */
	Loc typeArg(Loc l, int i, boolean quiet) {
		if (l == null) return null;
		TypeReference[] args = null;
		if (l.tr() instanceof ParameterizedSingleTypeReference p) args = p.typeArguments;
		else if (l.tr() instanceof ParameterizedQualifiedTypeReference q) args = q.typeArguments[q.typeArguments.length - 1];
		if (!l.leaf() || args == null || args.length == 0 || !(l.type() instanceof ParameterizedTypeBinding pt)
				|| pt.arguments == null || i >= args.length || i >= pt.arguments.length) {
			if (!quiet) miss(l.kind() + ":no-type-argument");
			return null;
		}
		TypeReference a = args[i];
		TypeBinding t = pt.arguments[i];
		if (a instanceof Wildcard w) {
			if (w.bound == null || !(t instanceof WildcardBinding wb) || wb.bound == null) {
				if (!quiet) miss(l.kind() + ":unbounded-wildcard");
				return null;
			}
			a = w.bound;
			t = wb.bound;
		}
		if (a == null || t == null || t.isBaseType()) return null;
		String kind = l.kind().endsWith("<>") ? l.kind() : l.kind() + "<>";
		return new Loc(a, t, l.file(), -1, kind, l.descr() + "<" + i + ">", false, 0);
	}

	/** A null annotation right before {@code offset}, or at it (a type reference's range starts at its type annotations). */
	static boolean annotatedBefore(String c, int offset) {
		int i = offset;
		while (i > 0 && Character.isWhitespace(c.charAt(i - 1))) i--;
		if (c.startsWith(ANNOT, i - ANNOT.length()) || c.startsWith("@NonNull", i - "@NonNull".length())) return true;
		return c.startsWith(ANNOT, offset) || c.startsWith("@NonNull", offset);
	}

	/** The offset of the bracket (or varargs ellipsis) that annotates array level {@code l.dim}. */
	static int bracket(String c, Loc l) {
		int want = l.varargs() ? l.dim() - 1 : l.dim();
		int depth = 0, seen = 0;
		for (int i = l.tr().sourceStart; i < c.length(); i++) {
			char ch = c.charAt(i);
			if (ch == '<') depth++;
			else if (ch == '>') {
				if (depth == 0) break;
				depth--;
			} else if (depth == 0) {
				if (want < 0 && ch == '.' && c.startsWith("...", i)) return i;
				if (ch == '[') {
					if (seen == want) return i;
					seen++;
				} else if (i > Math.max(l.tr().sourceEnd, l.limit()) && ";=,(){".indexOf(ch) >= 0) break;
			}
		}
		return -1;
	}

	Slot slot(Loc l) {
		if (l == null) return null;
		if (l.type().isBaseType()) { miss(l.kind() + ":base-type"); return null; }
		String c = content(l.file());
		int offset;
		String text;
		if (l.leaf()) {
			if (l.tr() instanceof QualifiedTypeReference q) offset = (int) (q.sourcePositions[q.sourcePositions.length - 1] >>> 32);
			else offset = l.tr().sourceStart;
			text = ANNOT + " ";
		} else {
			offset = bracket(c, l);
			if (offset < 0) { miss(l.kind() + ":no-dimension"); return null; }
			text = " " + ANNOT;
		}
		if (annotatedBefore(c, offset)) return new Slot(l.file(), -1, text, l.kind(), l.descr(), lineOf(l.file(), offset));
		return new Slot(l.file(), offset, text, l.kind(), l.descr(), lineOf(l.file(), offset));
	}

	static String fileOf(ReferenceBinding type) {
		if (type instanceof SourceTypeBinding st && st.scope != null)
			return new String(st.scope.referenceCompilationUnit().getFileName());
		return null;
	}

	static String readable(MethodBinding m) {
		StringBuilder b = new StringBuilder();
		b.append(m.declaringClass.readableName()).append('#').append(m.selector).append('(');
		for (int i = 0; i < m.parameters.length; i++) {
			if (i > 0) b.append(", ");
			b.append(m.parameters[i].shortReadableName());
		}
		return b.append(')').toString();
	}

	// ---- index, built after beginToCompile (every source field / method has its binding) ----

	void index(CompilationUnitDeclaration unit) {
		if (unit.types == null) return;
		String file = new String(unit.getFileName());
		for (TypeDeclaration t : unit.types) index(t, file);
	}

	void index(TypeDeclaration t, String file) {
		if (t.binding != null) {
			this.typeDecls.put(t.binding, t);
			this.declFiles.put(t.binding, file);
		}
		if (t.fields != null) {
			for (FieldDeclaration f : t.fields) {
				if (f.binding != null && f.type != null)
					indexField(f, f.binding, file);
			}
		}
		if (t.methods != null) {
			for (AbstractMethodDeclaration m : t.methods) {
				if (m.binding != null) indexMethod(m, m.binding, file);
			}
		}
		if (t.memberTypes != null) {
			for (TypeDeclaration m : t.memberTypes) index(m, file);
		}
	}

	void indexField(FieldDeclaration f, FieldBinding b, String file) {
		this.fieldDecls.put(b, f);
		this.declFiles.put(b, file);
	}

	void indexMethod(AbstractMethodDeclaration m, MethodBinding b, String file) {
		this.methodDecls.put(b, m);
		this.declFiles.put(b, file);
	}

	AbstractMethodDeclaration methodDecl(MethodBinding b) {
		AbstractMethodDeclaration m = this.methodDecls.get(b);
		if (m == null) {
			String file = fileOf(b.declaringClass);
			m = file == null ? null : b.sourceMethod();
			if (m != null) indexMethod(m, b, file);
		}
		return m;
	}

	// ---- declarations ----

	Loc fieldLoc(FieldBinding b) {
		if (b == null || !b.isValidBinding()) return null;
		b = b.original();
		FieldDeclaration f = this.fieldDecls.get(b);
		String file = this.declFiles.get(b);
		if (f == null) {
			file = fileOf(b.declaringClass);
			f = file == null ? null : b.sourceField();
		}
		if (f == null) { miss("field:binary " + new String(b.declaringClass.readableName()) + "." + new String(b.name)); return null; }
		String descr = new String(b.declaringClass.readableName()) + "." + new String(b.name);
		if (b.isStatic() && b.isFinal() && f.initialization != null && !(f.initialization instanceof NullLiteral))
			this.constants.add(rel(file) + "\tfield\t" + descr);
		return loc(f.type, f.sourceStart, b.type, file, "field", descr, false);
	}

	Loc returnLoc(MethodBinding b) {
		if (b == null || !b.isValidBinding()) return null;
		b = b.original();
		AbstractMethodDeclaration m = methodDecl(b);
		if (m == null) { miss("return:binary " + readable(b)); return null; }
		if (!(m instanceof MethodDeclaration md) || md.returnType == null) { miss("return:constructor"); return null; }
		return loc(md.returnType, md.sourceStart, b.returnType, this.declFiles.get(b), "return", readable(b), false);
	}

	/** An anonymous class's constructor stands for the super constructor it calls. */
	MethodBinding throughAnonymous(MethodBinding b) {
		if (b.isConstructor() && b.declaringClass.isAnonymousType()
				&& methodDecl(b) instanceof ConstructorDeclaration cd && cd.constructorCall != null && cd.constructorCall.binding != null)
			return cd.constructorCall.binding.original();
		return b;
	}

	Loc paramLoc(MethodBinding b, int i) {
		if (b == null || !b.isValidBinding()) return null;
		b = throughAnonymous(b.original());
		AbstractMethodDeclaration m = methodDecl(b);
		TypeDeclaration record = m == null && b.isConstructor() && b.declaringClass.isRecord() ? this.typeDecls.get(b.declaringClass) : null;
		if (record != null && i < record.recordComponents.length && i < b.parameters.length) {
			RecordComponent d = record.recordComponents[i];
			return loc(d.type, d.sourceStart, b.parameters[i], this.declFiles.get(b.declaringClass), "component",
					new String(b.declaringClass.readableName()) + "." + new String(d.name), false);
		}
		if (m == null) { miss("param:binary " + readable(b)); return null; }
		if (m.arguments == null || i >= m.arguments.length || i >= b.parameters.length) { miss("param:out-of-range"); return null; }
		Argument a = m.arguments[i];
		return loc(a.type, a.sourceStart, b.parameters[i], this.declFiles.get(b), "param",
				readable(b) + " " + new String(a.name), a.isVarArgs());
	}

	/** The declaration of a local variable or parameter, as written (its type arguments are not inferred). */
	Loc declaredLoc(LocalVariableBinding l) {
		if (l.declaration instanceof Argument a && l.isParameter()) {
			if (l.declaringScope != null && l.declaringScope.referenceContext() instanceof LambdaExpression lam) {
				List<Loc> ls = lambdaParamLocs(lam, a);
				return ls.isEmpty() ? null : ls.get(0);
			}
			MethodScope ms = l.declaringScope == null ? null : l.declaringScope.methodScope();
			if (ms != null && ms.referenceContext instanceof AbstractMethodDeclaration m && m.binding != null && m.arguments != null) {
				for (int i = 0; i < m.arguments.length; i++)
					if (m.arguments[i] == a) return paramLoc(m.binding, i);
			}
			// a catch parameter or a pattern variable: a local
		}
		if (l.declaration == null) { miss("local:no-declaration"); return null; }
		return loc(l.declaration.type, l.declaration.sourceStart, l.type, this.curFile, "local",
				new String(l.name) + " @" + rel(this.curFile) + ":" + lineOf(this.curFile, l.declaration.sourceStart), false);
	}

	static List<Loc> one(Loc l) {
		return l == null ? List.of() : List.of(l);
	}

	// ---- type variables ----

	/**
	 * The type argument at {@code l} that substitutes {@code tv} (declared by {@code decl}), found
	 * through the supertypes of {@code l}'s generic type.
	 */
	Loc mapTypeVariable(Loc l, ReferenceBinding decl, TypeVariableBinding tv) {
		if (l == null) return null;
		if (!l.leaf() || !(l.type() instanceof ReferenceBinding rb) || !(rb.erasure() instanceof ReferenceBinding g)) {
			miss("typevar:not-a-class-type");
			return null;
		}
		TypeVariableBinding[] gv = g.typeVariables();
		if (gv == null || gv.length == 0) { miss("typevar:raw-or-not-generic"); return null; }
		TypeBinding sup = g.findSuperTypeOriginatingFrom(decl.erasure());
		int rank;
		if (sup == null) {
			miss("typevar:no-supertype");
			return null;
		} else if (TypeBinding.equalsEquals(sup.original(), g.original()) && !(sup instanceof ParameterizedTypeBinding)) {
			rank = tv.rank;
		} else if (sup instanceof ParameterizedTypeBinding p && p.arguments != null && tv.rank < p.arguments.length
				&& p.arguments[tv.rank] instanceof TypeVariableBinding v && v.declaringElement instanceof ReferenceBinding de
				&& TypeBinding.equalsEquals(de.original(), g.original())) {
			rank = v.rank;
		} else {
			miss("typevar:fixed-by-supertype");
			return null;
		}
		return typeArg(l, rank, false);
	}

	/** Where {@code receiver}'s declared type substitutes {@code tv}. */
	List<Loc> typeVariableLocs(Expression receiver, Binding declaring, TypeVariableBinding tv) {
		if (!(declaring instanceof ReferenceBinding decl)) { miss("typevar:method-type-variable"); return List.of(); }
		if (receiver == null || receiver instanceof ThisReference) { miss("typevar:this-receiver"); return List.of(); }
		List<Loc> out = new ArrayList<>();
		for (Loc l : typedLocs(receiver)) {
			Loc a = mapTypeVariable(l, decl, tv);
			if (a != null) out.add(a);
		}
		return out;
	}

	/** The functional type a lambda is assigned to, mapped to {@code tv} of its SAM's interface. */
	List<Loc> lambdaTypeVariable(LambdaExpression lam, TypeVariableBinding tv) {
		if (!(tv.declaringElement instanceof ReferenceBinding decl)) { miss("lambda:method-type-variable"); return List.of(); }
		Supplier<List<Loc>> t = this.unitIndex.lambdaTargets.get(lam);
		if (t == null) { miss("lambda:no-target"); return List.of(); }
		TypeVariableBinding outer = this.lambdaVar;
		boolean outerDone = this.lambdaDone;
		this.lambdaVar = tv;
		this.lambdaDone = false;
		List<Loc> targets;
		boolean done;
		try {
			targets = t.get();
		} finally {
			done = this.lambdaDone;
			this.lambdaVar = outer;
			this.lambdaDone = outerDone;
		}
		if (done) return targets;
		List<Loc> out = new ArrayList<>();
		for (Loc l : targets) {
			Loc a = mapTypeVariable(l, decl, tv);
			if (a != null) out.add(a);
		}
		return out;
	}

	List<Loc> lambdaReturnLocs(LambdaExpression lam) {
		if (lam.descriptor == null || !lam.descriptor.isValidBinding()) { miss("lambda:no-descriptor"); return List.of(); }
		MethodBinding o = lam.descriptor.original();
		if (o.returnType instanceof TypeVariableBinding tv) return lambdaTypeVariable(lam, tv);
		return one(returnLoc(o));
	}

	List<Loc> lambdaParamLocs(LambdaExpression lam, Argument a) {
		if (lam.descriptor == null || !lam.descriptor.isValidBinding() || lam.arguments == null) { miss("lambda:no-descriptor"); return List.of(); }
		int i = java.util.Arrays.asList(lam.arguments).indexOf(a);
		MethodBinding o = lam.descriptor.original();
		if (i < 0 || i >= o.parameters.length) { miss("lambda:param-out-of-range"); return List.of(); }
		if (o.parameters[i] instanceof TypeVariableBinding tv) return lambdaTypeVariable(lam, tv);
		return one(paramLoc(o, i));
	}

	// ---- provenance ----

	/** The declared types {@code e} is read through (its type arguments are not flow-inferred). */
	List<Loc> typedLocs(Expression e) {
		if (e instanceof CastExpression c) {
			if (c.type == null || c.resolvedType == null) return List.of();
			return one(loc(c.type, -1, c.resolvedType, this.curFile, "cast", "cast @" + rel(this.curFile) + ":" + lineOf(this.curFile, c.sourceStart), false));
		}
		if (e instanceof Assignment a) return typedLocs(a.lhs);
		if (e instanceof MessageSend m) {
			if (m.binding == null || !m.binding.isValidBinding()) return List.of();
			MethodBinding o = m.binding.original();
			if (methodDecl(o) == null && o.returnType instanceof TypeVariableBinding tv) return typeVariableLocs(m.receiver, tv.declaringElement, tv);
			return one(returnLoc(o));
		}
		if (e instanceof ArrayReference ar) {
			List<Loc> out = new ArrayList<>();
			for (Loc l : typedLocs(ar.receiver)) {
				Loc c = component(l, false);
				if (c != null) out.add(c);
			}
			return out;
		}
		Binding b = nameBinding(e);
		if (b instanceof FieldBinding f) return one(fieldLoc(f));
		if (b instanceof LocalVariableBinding l) return one(declaredLoc(l));
		miss("typed:" + (e == null ? "null" : e.getClass().getSimpleName()));
		return List.of();
	}

	static Binding nameBinding(Expression e) {
		if (e instanceof SingleNameReference s) return s.binding;
		if (e instanceof QualifiedNameReference q)
			return q.otherBindings != null && q.otherBindings.length > 0 ? q.otherBindings[q.otherBindings.length - 1] : q.binding;
		if (e instanceof FieldReference f) return f.binding;
		return null;
	}

	/**
	 * What reaches {@code e}'s value at {@code at} that no declaration carries: {@code null} (a null literal) and
	 * {@code element} (an array slot, which {@code @NonNullByDefault} trusts and {@code new T[n]} leaves null);
	 * through casts, assignments, conditionals and a local's reaching definitions, as {@link #valueLocs}.
	 */
	Set<String> literalSources(Expression e, int at, Set<LocalVariableBinding> seen) {
		Set<String> out = new LinkedHashSet<>();
		if (e instanceof CastExpression c) return literalSources(c.expression, at, seen);
		if (e instanceof Assignment a && !(e instanceof CompoundAssignment)) return literalSources(a.expression, at, seen);
		if (e instanceof ConditionalExpression c) {
			out.addAll(literalSources(c.valueIfTrue, at, seen));
			out.addAll(literalSources(c.valueIfFalse, at, seen));
			return out;
		}
		if (e instanceof NullLiteral) return Set.of("null");
		if (e instanceof ArrayReference) return Set.of("element");
		if (nameBinding(e) instanceof LocalVariableBinding l && !(l.isParameter() && l.declaration instanceof Argument)) {
			if (!seen.add(l) || this.unitIndex.foreach.get(l.declaration) != null) return out;
			for (Def d : this.unitIndex.reaching(l, at)) out.addAll(literalSources(d.value(), d.start(), seen));
		}
		return out;
	}

	/** The declarations whose (top-level) value {@code e} reads at {@code at}; locals through their reaching definitions. */
	List<Loc> valueLocs(Expression e, int at, Set<LocalVariableBinding> seen) {
		if (e instanceof CastExpression c) return valueLocs(c.expression, at, seen);
		if (e instanceof Assignment a && !(e instanceof CompoundAssignment)) return valueLocs(a.expression, at, seen);
		if (e instanceof ConditionalExpression c) {
			List<Loc> out = new ArrayList<>(valueLocs(c.valueIfTrue, at, seen));
			out.addAll(valueLocs(c.valueIfFalse, at, seen));
			return out;
		}
		if (e instanceof NullLiteral) return List.of();
		if (e instanceof MessageSend || e instanceof ArrayReference) return typedLocs(e);
		Binding b = nameBinding(e);
		if (b instanceof FieldBinding f) return one(fieldLoc(f));
		if (b instanceof LocalVariableBinding l) {
			if (l.isParameter() && l.declaration instanceof Argument) return one(declaredLoc(l));
			if (!seen.add(l)) return List.of();
			ForeachStatement fe = this.unitIndex.foreach.get(l.declaration);
			if (fe != null) return foreachElement(fe);
			List<Def> defs = this.unitIndex.reaching(l, at);
			if (defs.isEmpty()) { miss("local:no-reaching-definition"); return List.of(); }
			List<Loc> out = new ArrayList<>();
			for (Def d : defs) out.addAll(valueLocs(d.value(), d.start(), seen));
			return out;
		}
		miss("value:" + (e == null ? "null" : e.getClass().getSimpleName()));
		return List.of();
	}

	/** The element type a for-each variable reads: the array's component or the {@code Iterable}'s argument. */
	List<Loc> foreachElement(ForeachStatement fe) {
		TypeBinding ct = fe.collection == null ? null : fe.collection.resolvedType;
		List<Loc> out = new ArrayList<>();
		if (ct instanceof ArrayBinding) {
			for (Loc l : typedLocs(fe.collection)) {
				Loc c = component(l, false);
				if (c != null) out.add(c);
			}
			return out;
		}
		if (!(ct instanceof ReferenceBinding rb)) { miss("foreach:no-type"); return out; }
		ReferenceBinding it = rb.findSuperTypeOriginatingFrom(TypeIds.T_JavaLangIterable, false);
		if (it == null || !(it.erasure() instanceof ReferenceBinding itg) || itg.typeVariables().length != 1) { miss("foreach:not-iterable"); return out; }
		for (Loc l : typedLocs(fe.collection)) {
			Loc a = mapTypeVariable(l, itg, itg.typeVariables()[0]);
			if (a != null) out.add(a);
		}
		return out;
	}

	// ---- per-unit index of receiving positions, null comparisons and local definitions ----

	record Def(int start, Expression value) {}

	record Recv(Expression e, Supplier<List<Loc>> target) {}

	/** The SAM type variable a lambda asks its target for, and whether a binary target answered it directly. */
	TypeVariableBinding lambdaVar;
	boolean lambdaDone;
	CompilationUnitDeclaration curUnit;
	boolean providedTop;
	String curFile;
	UnitIndex unitIndex;

	final class UnitIndex extends ASTVisitor {
		final List<Recv> receiving = new ArrayList<>();
		final IdentityHashMap<Expression, Supplier<List<Loc>>> recvOf = new IdentityHashMap<>();
		final List<Expression> compared = new ArrayList<>();
		final IdentityHashMap<LocalVariableBinding, List<Def>> defs = new IdentityHashMap<>();
		final IdentityHashMap<LocalDeclaration, ForeachStatement> foreach = new IdentityHashMap<>();
		final IdentityHashMap<LambdaExpression, Supplier<List<Loc>>> lambdaTargets = new IdentityHashMap<>();
		final List<int[]> regions = new ArrayList<>();
		final List<int[]> loops = new ArrayList<>();
		final List<Supplier<List<Loc>>> returns = new ArrayList<>();
		/** Every {@code System.arraycopy}: its {@code Object} parameters hide the component types from JDT's analysis. */
		final List<MessageSend> copies = new ArrayList<>();
		/** `null` literals two or more conditionals deep, which JDT never checks against the target (probe-syn/U.java). */
		final Set<Expression> nestedNull = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

		void markNested(Expression x, int depth) {
			if (x instanceof ConditionalExpression c) {
				markNested(c.valueIfTrue, depth + 1);
				markNested(c.valueIfFalse, depth + 1);
			} else if (x instanceof NullLiteral && depth >= 2) {
				this.nestedNull.add(x);
			}
		}

		UnitIndex(CompilationUnitDeclaration unit) {
			unit.traverse(this, unit.scope);
		}

		void region(ASTNode n) {
			if (n != null) this.regions.add(new int[] { n.sourceStart, n.sourceEnd });
		}

		void receive(Expression e, Supplier<List<Loc>> t) {
			if (e == null) return;
			this.receiving.add(new Recv(e, t));
			this.recvOf.putIfAbsent(e, t);
			if (e instanceof LambdaExpression l) this.lambdaTargets.putIfAbsent(l, t);
			else if (e instanceof ConditionalExpression c) {
				receive(c.valueIfTrue, t);
				receive(c.valueIfFalse, t);
				markNested(c, 0);
			} else if (e instanceof CastExpression c) receive(c.expression, t);
			else if (e instanceof ArrayInitializer ai && ai.expressions != null) {
				Supplier<List<Loc>> ct = () -> {
					List<Loc> out = new ArrayList<>();
					for (Loc l : t.get()) {
						Loc c = component(l, false);
						if (c != null) out.add(c);
					}
					return out;
				};
				for (Expression x : ai.expressions) receive(x, ct);
			}
		}

		void args(Expression call, Expression[] args, MethodBinding b, Expression receiver) {
			if (args == null) return;
			for (int i = 0; i < args.length; i++) {
				final int k = i;
				receive(args[i], () -> argumentTarget(call, b, k, args, receiver));
			}
		}

		void define(LocalVariableBinding l, int start, Expression value) {
			if (l != null && value != null) this.defs.computeIfAbsent(l, x -> new ArrayList<>()).add(new Def(start, value));
		}

		/** The definitions of {@code l} that may reach {@code at}: back to the first that dominates it, and any later one in an enclosing loop. */
		List<Def> reaching(LocalVariableBinding l, int at) {
			List<Def> ds = this.defs.getOrDefault(l, List.of());
			List<Def> out = new ArrayList<>();
			for (int k = ds.size() - 1; k >= 0; k--) {
				Def d = ds.get(k);
				if (d.start() >= at) continue;
				out.add(d);
				if (dominates(d.start(), at)) break;
			}
			for (int[] loop : this.loops) {
				if (loop[0] <= at && at <= loop[1]) {
					for (Def d : ds)
						if (d.start() > at && d.start() <= loop[1] && !out.contains(d)) out.add(d);
				}
			}
			return out;
		}

		boolean dominates(int def, int at) {
			for (int[] r : this.regions)
				if (r[0] <= def && def <= r[1] && !(r[0] <= at && at <= r[1])) return false;
			return true;
		}

		@Override public boolean visit(MethodDeclaration m, ClassScope s) { this.returns.add(() -> one(returnLoc(m.binding))); return true; }
		@Override public void endVisit(MethodDeclaration m, ClassScope s) { this.returns.remove(this.returns.size() - 1); }
		@Override public boolean visit(ConstructorDeclaration m, ClassScope s) { this.returns.add(() -> { miss("receiver:constructor-return"); return List.of(); }); return true; }
		@Override public void endVisit(ConstructorDeclaration m, ClassScope s) { this.returns.remove(this.returns.size() - 1); }
		@Override public boolean visit(LambdaExpression l, BlockScope s) {
			Supplier<List<Loc>> t = () -> lambdaReturnLocs(l);
			this.returns.add(t);
			if (l.body instanceof Expression e) receive(e, t);
			region(l);
			return true;
		}
		@Override public void endVisit(LambdaExpression l, BlockScope s) { this.returns.remove(this.returns.size() - 1); }
		@Override public boolean visit(TypeDeclaration t, BlockScope s) {
			this.regions.add(new int[] { t.declarationSourceStart, t.declarationSourceEnd });
			return true;
		}

		@Override public boolean visit(ReturnStatement r, BlockScope s) {
			if (!this.returns.isEmpty()) receive(r.expression, this.returns.get(this.returns.size() - 1));
			return true;
		}
		@Override public boolean visit(Assignment a, BlockScope s) {
			receive(a.expression, () -> assignedLocs(a.lhs));
			if (a.lhs instanceof SingleNameReference n && n.binding instanceof LocalVariableBinding l) define(l, a.sourceStart, a.expression);
			return true;
		}
		@Override public boolean visit(FieldDeclaration f, MethodScope s) {
			receive(f.initialization, () -> one(fieldLoc(f.binding)));
			return true;
		}
		@Override public boolean visit(LocalDeclaration l, BlockScope s) {
			if (l.binding != null) {
				receive(l.initialization, () -> one(declaredLoc(l.binding)));
				define(l.binding, l.declarationSourceStart, l.initialization);
			}
			return true;
		}
		@Override public boolean visit(MessageSend m, BlockScope s) {
			args(m, m.arguments, m.binding, m.receiver);
			if (arraycopy(m)) this.copies.add(m);
			return true;
		}
		@Override public boolean visit(AllocationExpression a, BlockScope s) { args(a, a.arguments, a.binding, null); return true; }
		@Override public boolean visit(QualifiedAllocationExpression a, BlockScope s) { args(a, a.arguments, a.binding, null); return true; }
		@Override public boolean visit(ExplicitConstructorCall c, BlockScope s) { args(null, c.arguments, c.binding, null); return true; }
		@Override public boolean visit(EqualExpression e, BlockScope s) {
			if (e.right instanceof NullLiteral) this.compared.add(e.left);
			else if (e.left instanceof NullLiteral) this.compared.add(e.right);
			return true;
		}

		@Override public boolean visit(IfStatement i, BlockScope s) { region(i.thenStatement); region(i.elseStatement); return true; }
		@Override public boolean visit(ConditionalExpression c, BlockScope s) { region(c.valueIfTrue); region(c.valueIfFalse); return true; }
		@Override public boolean visit(AND_AND_Expression e, BlockScope s) { region(e.right); return true; }
		@Override public boolean visit(OR_OR_Expression e, BlockScope s) { region(e.right); return true; }
		@Override public boolean visit(WhileStatement w, BlockScope s) { this.loops.add(new int[] { w.sourceStart, w.sourceEnd }); region(w.action); return true; }
		@Override public boolean visit(DoStatement d, BlockScope s) { this.loops.add(new int[] { d.sourceStart, d.sourceEnd }); return true; }
		@Override public boolean visit(ForStatement f, BlockScope s) {
			this.loops.add(new int[] { f.sourceStart, f.sourceEnd });
			region(f.action);
			if (f.increments != null) for (Statement x : f.increments) region(x);
			return true;
		}
		@Override public boolean visit(ForeachStatement f, BlockScope s) {
			this.loops.add(new int[] { f.sourceStart, f.sourceEnd });
			region(f.action);
			if (f.elementVariable != null) this.foreach.put(f.elementVariable, f);
			return true;
		}
		@Override public boolean visit(SwitchStatement w, BlockScope s) {
			if (w.statements != null && w.statements.length > 0) this.regions.add(new int[] { w.statements[0].sourceStart, w.sourceEnd });
			return true;
		}
		@Override public boolean visit(SwitchExpression w, BlockScope s) {
			if (w.statements != null && w.statements.length > 0) this.regions.add(new int[] { w.statements[0].sourceStart, w.sourceEnd });
			return true;
		}
		@Override public boolean visit(TryStatement t, BlockScope s) {
			if (t.catchBlocks != null) for (Block b : t.catchBlocks) region(b);
			return true;
		}

		Recv find(int start, int end) {
			for (Recv r : this.receiving) if (r.e().sourceStart == start && r.e().sourceEnd == end) return r;
			for (Recv r : this.receiving) if (parenthesized(r.e(), start, end)) return r;
			return null;
		}

		Expression comparedAt(int start, int end) {
			for (Expression e : this.compared) if (e.sourceStart == start && e.sourceEnd == end) return e;
			for (Expression e : this.compared) if (parenthesized(e, start, end)) return e;
			for (Expression e : this.compared) if (e.sourceEnd == end && nameStart(e) == start) return e;
			return null;
		}
	}

	/** Where the last name of a field access starts (a problem may mark only that token). */
	static int nameStart(Expression e) {
		if (e instanceof FieldReference f) return (int) (f.nameSourcePosition >>> 32);
		if (e instanceof QualifiedNameReference q) return (int) (q.sourcePositions[q.sourcePositions.length - 1] >>> 32);
		return -1;
	}

	/** {@code e} is the range {@code start..end} minus parentheses. */
	boolean parenthesized(Expression e, int start, int end) {
		if (e.sourceStart < start || e.sourceEnd > end) return false;
		String c = content(this.curFile);
		for (int i = start; i < e.sourceStart; i++) if (c.charAt(i) != '(' && !Character.isWhitespace(c.charAt(i))) return false;
		for (int i = e.sourceEnd + 1; i <= end; i++) if (c.charAt(i) != ')' && !Character.isWhitespace(c.charAt(i))) return false;
		return true;
	}

	/** Where an argument flows: the parameter, a varargs element, or the receiver's type argument for a binary generic method. */
	List<Loc> argumentTarget(Expression call, MethodBinding b, int i, Expression[] args, Expression receiver) {
		if (b == null || !b.isValidBinding()) { miss("receiver:no-binding"); return List.of(); }
		MethodBinding o = throughAnonymous(b.original());
		int last = o.parameters.length - 1;
		boolean element = false;
		if (o.isVarargs() && i >= last) {
			TypeBinding at = args[i].resolvedType;
			element = !(args.length == o.parameters.length && (at == null || at.dimensions() == o.parameters[last].dimensions() || at == TypeBinding.NULL));
		}
		int p = Math.min(i, last);
		if (p < 0) { miss("receiver:no-parameter"); return List.of(); }
		boolean binary = methodDecl(o) == null && !(o.isConstructor() && this.typeDecls.containsKey(o.declaringClass));
		if (binary && args[i] instanceof LambdaExpression && this.lambdaVar != null) {
			TypeVariableBinding sv = this.lambdaVar;
			this.lambdaDone = true;
			if (o.parameters[p] instanceof ParameterizedTypeBinding pp && pp.arguments != null && sv.rank < pp.arguments.length
					&& sv.declaringElement instanceof ReferenceBinding si && TypeBinding.equalsEquals(pp.erasure(), si.erasure())) {
				TypeBinding a = pp.arguments[sv.rank];
				if (a instanceof WildcardBinding w) a = w.bound;
				if (a instanceof TypeVariableBinding av) {
					if (av.declaringElement instanceof ReferenceBinding c) return typeVariableLocs(receiver, c, av);
					return resultLocs(call, o, av);
				}
			}
			miss("lambda:binary-target " + readable(o));
			return List.of();
		}
		if (binary) {
			if (o.parameters[p] instanceof TypeVariableBinding tv && tv.declaringElement instanceof ReferenceBinding && !element)
				return typeVariableLocs(receiver, tv.declaringElement, tv);
			if (!element && (o.typeVariables.length > 0 || o.declaringClass.typeVariables().length > 0))
				return genericResult(call, o, o.parameters[p], args[i], receiver);
			miss("param:binary " + readable(o));
			return List.of();
		}
		Loc l = paramLoc(o, p);
		return one(element ? component(l, false) : l);
	}

	/** Where {@code tv} occurs in {@code t}: each path a list of type-argument indices, -1 for an array component. */
	static void paths(TypeBinding t, TypeVariableBinding tv, List<Integer> prefix, List<List<Integer>> out) {
		if (t == null) return;
		if (t instanceof WildcardBinding w) { paths(w.bound, tv, prefix, out); return; }
		if (t instanceof TypeVariableBinding v && TypeBinding.equalsEquals(v, tv)) { out.add(new ArrayList<>(prefix)); return; }
		if (t instanceof ArrayBinding a) {
			prefix.add(-1);
			paths(a.elementsType(), tv, prefix, out);
			prefix.remove(prefix.size() - 1);
		} else if (t instanceof ParameterizedTypeBinding pt && pt.arguments != null) {
			for (int i = 0; i < pt.arguments.length; i++) {
				prefix.add(i);
				paths(pt.arguments[i], tv, prefix, out);
				prefix.remove(prefix.size() - 1);
			}
		}
	}

	/** The type at {@code path} in {@code t}, after viewing {@code t} as {@code shape}'s generic type. */
	static TypeBinding at(TypeBinding t, TypeBinding shape, List<Integer> path) {
		for (int step : path) {
			if (t == null) return null;
			if (step < 0) {
				if (!(t instanceof ArrayBinding a) || !(shape instanceof ArrayBinding sa)) return null;
				t = a.elementsType();
				shape = sa.elementsType();
			} else {
				if (shape instanceof WildcardBinding sw) shape = sw.bound;
				if (!(shape instanceof ParameterizedTypeBinding sp) || !(t instanceof ReferenceBinding rb)) return null;
				TypeBinding v = rb.findSuperTypeOriginatingFrom(sp.erasure());
				if (!(v instanceof ParameterizedTypeBinding vp) || vp.arguments == null || step >= vp.arguments.length) return null;
				t = vp.arguments[step];
				t = argument(t);
				shape = sp.arguments[step];
			}
		}
		return t;
	}

	/** {@code path} walked down a declaration's type. */
	Loc walk(Loc l, List<Integer> path) {
		for (int step : path) l = step < 0 ? component(l, false) : typeArg(l, step, false);
		return l;
	}

	/**
	 * A binary generic method: where the argument's nullable positions meet a method type
	 * variable, the same variable in the result is nullable, so the call's own receiver is.
	 */
	List<Loc> genericResult(Expression call, MethodBinding o, TypeBinding param, Expression arg, Expression receiver) {
		List<Loc> out = new ArrayList<>();
		List<TypeVariableBinding> tvs = new ArrayList<>(java.util.Arrays.asList(o.typeVariables));
		tvs.addAll(java.util.Arrays.asList(o.declaringClass.typeVariables()));
		for (TypeVariableBinding tv : tvs) {
			List<List<Integer>> pp = new ArrayList<>();
			paths(param, tv, new ArrayList<>(), pp);
			for (List<Integer> p : pp) {
				boolean nul = p.isEmpty() ? this.providedTop || nullable(arg.resolvedType) : nullable(at(arg.resolvedType, param, p));
				if (!nul) continue;
				if (p.isEmpty() && nonNullResult(o)) return List.of();
				if (tv.declaringElement instanceof ReferenceBinding c) out.addAll(typeVariableLocs(receiver, c, tv));
				else out.addAll(resultLocs(call, o, tv));
			}
		}
		if (out.isEmpty()) miss("generic:unlocated " + readable(o));
		return out;
	}

	/** {@code Objects.requireNonNull}: the argument's null stops at the call (NARROW-12), so the call's receiver gets none. */
	static boolean nonNullResult(MethodBinding o) {
		return java.util.Arrays.equals(o.selector, "requireNonNull".toCharArray())
				&& "java.util.Objects".equals(new String(o.declaringClass.readableName()));
	}

	/** {@code System.arraycopy(src, srcPos, dest, destPos, length)}. */
	static boolean arraycopy(MessageSend m) {
		return m.arguments != null && m.arguments.length == 5 && m.binding != null && m.binding.isValidBinding()
				&& java.util.Arrays.equals(m.binding.selector, "arraycopy".toCharArray())
				&& "java.lang.System".equals(new String(m.binding.declaringClass.readableName()));
	}

	/** The component positions of the arrays {@code e} is declared as. */
	List<Loc> components(Expression e) {
		List<Loc> out = new ArrayList<>();
		for (Loc l : typedLocs(e)) {
			Loc c = component(l, true);
			if (c != null) out.add(c);
		}
		return out;
	}

	int arraycopySignals;

	/** {@code System.arraycopy} stores the source's slots in the destination's: a nullable source component makes the destination's nullable. */
	void arraycopies(CompilationUnitDeclaration unit) {
		if (unit != this.curUnit) {
			this.curUnit = unit;
			this.curFile = new String(unit.getFileName());
			this.unitIndex = new UnitIndex(unit);
		}
		for (MessageSend m : this.unitIndex.copies) {
			String site = rel(this.curFile) + ":" + lineOf(this.curFile, m.sourceStart);
			List<Loc> srcs = components(m.arguments[0]);
			List<Loc> dests = components(m.arguments[2]);
			if (srcs.isEmpty() || dests.isEmpty()) {
				if (!(m.arguments[0].resolvedType instanceof ArrayBinding a && a.elementsType().isBaseType()))
					this.misses.add(site + "\tarraycopy\t" + (srcs.isEmpty() ? "source" : "destination") + " not located\t" + m.sourceStart + "-" + m.sourceEnd + "\t" + m);
				continue;
			}
			for (Loc s : srcs)
				for (Loc d : dests) {
					List<Loc> out = new ArrayList<>();
					diff(d, s.type(), out, true);
					for (Loc t : out) {
						Slot slot = slot(t);
						if (slot == null) continue;
						this.arraycopySignals++;
						record(slot, "arraycopy", site);
						String rel = t.descr().substring(d.descr().length());
						edge(LEVELS ? node(s, rel) : node(s), node(slot), "arraycopy");
					}
				}
		}
	}

	/** Where {@code tv} occurs in {@code o}'s result, on the declaration that receives the call {@code call}. */
	List<Loc> resultLocs(Expression call, MethodBinding o, TypeVariableBinding tv) {
		Supplier<List<Loc>> ct = call == null ? null : this.unitIndex.recvOf.get(call);
		if (ct == null) { miss("generic:result-not-received " + readable(o)); return List.of(); }
		List<Loc> out = new ArrayList<>();
		for (Loc t : ct.get()) {
			TypeBinding view = o.returnType;
			if (!(view instanceof TypeVariableBinding) && !TypeBinding.equalsEquals(t.type().erasure(), view.erasure()))
				view = view.findSuperTypeOriginatingFrom(t.type().erasure());
			if (view == null) { miss("generic:result-type-differs " + readable(o)); continue; }
			List<List<Integer>> rp = new ArrayList<>();
			paths(view, tv, new ArrayList<>(), rp);
			for (List<Integer> r : rp) {
				Loc x = walk(t, r);
				if (x != null) out.add(x);
			}
		}
		return out;
	}

	/** The declaration an assignment writes. */
	List<Loc> assignedLocs(Expression lhs) {
		if (lhs instanceof ArrayReference ar) return typedLocs(ar);
		Binding b = nameBinding(lhs);
		if (b instanceof FieldBinding f) return one(fieldLoc(f));
		if (b instanceof LocalVariableBinding l) return one(declaredLoc(l));
		miss("assigned:" + lhs.getClass().getSimpleName());
		return List.of();
	}

	/** Every position below the top of {@code mine} where {@code theirs} is {@code @Nullable} and {@code mine} is not. */
	void diff(Loc mine, TypeBinding theirs, List<Loc> out, boolean top) {
		if (mine == null || theirs == null) return;
		TypeBinding m = mine.type();
		if (top && nullable(theirs) && !nullable(m)) out.add(mine);
		if (!mine.leaf()) {
			if (theirs instanceof ArrayBinding ta && ta.dimensions() == m.dimensions())
				diff(component(mine, true), ta.elementsType(), out, true);
			return;
		}
		if (m instanceof ParameterizedTypeBinding mp && theirs instanceof ReferenceBinding tr && mp.arguments != null) {
			TypeBinding ts = tr.findSuperTypeOriginatingFrom(mp.erasure());
			if (ts instanceof ParameterizedTypeBinding tp && tp.arguments != null && tp.arguments.length == mp.arguments.length) {
				for (int i = 0; i < tp.arguments.length; i++)
					diff(typeArg(mine, i, true), argument(tp.arguments[i]), out, true);
			} else if (theirs instanceof ParameterizedTypeBinding tp && tp.arguments != null
					&& mp.erasure() instanceof ReferenceBinding g
					&& g.findSuperTypeOriginatingFrom(tp.erasure()) instanceof ParameterizedTypeBinding gs
					&& gs.arguments != null && gs.arguments.length == tp.arguments.length) {
				// theirs is a supertype of mine: compare through mine's view of it
				for (int i = 0; i < gs.arguments.length; i++) {
					if (gs.arguments[i] instanceof TypeVariableBinding v && v.declaringElement instanceof ReferenceBinding de
							&& TypeBinding.equalsEquals(de.original(), g.original()))
						diff(typeArg(mine, v.rank, true), argument(tp.arguments[i]), out, true);
				}
			}
		}
	}

	/** A type argument as a value type: a wildcard's or a capture's bound. */
	static TypeBinding argument(TypeBinding t) {
		if (t instanceof CaptureBinding c && c.wildcard != null) t = c.wildcard;
		if (t instanceof WildcardBinding w) t = w.bound;
		return t;
	}

	/** A type with no array level and no type argument: a mismatch on it can only be top-level. */
	static boolean flat(TypeBinding t) {
		return t != null && !(t instanceof ArrayBinding) && !(t instanceof ParameterizedTypeBinding);
	}

	// ---- problem → slot ----

	static final Set<Integer> PROVIDED = Set.of(
			IProblem.RequiredNonNullButProvidedNull,
			IProblem.RequiredNonNullButProvidedPotentialNull,
			IProblem.RequiredNonNullButProvidedSpecdNullable);
	static final Set<Integer> TYPE_MISMATCH = Set.of(
			IProblem.NullityMismatchingTypeAnnotation,
			IProblem.NullityMismatchingTypeAnnotationSuperHint);
	static final Set<Integer> CHECKED = Set.of(
			IProblem.RedundantNullCheckAgainstNonNullType,
			IProblem.RedundantNullCheckOnNonNullExpression,
			IProblem.RedundantNullCheckOnNonNullLocalVariable,
			IProblem.RedundantNullCheckOnNonNullMessageSend,
			IProblem.RedundantNullCheckOnNonNullSpecdField,
			IProblem.RedundantNullCheckOnSpecdNonNullLocalVariable,
			IProblem.RedundantNullCheckOnField,
			IProblem.NonNullExpressionComparisonYieldsFalse,
			IProblem.NonNullLocalVariableComparisonYieldsFalse,
			IProblem.NonNullMessageSendComparisonYieldsFalse,
			IProblem.NonNullSpecdFieldComparisonYieldsFalse,
			IProblem.SpecdNonNullLocalVariableComparisonYieldsFalse,
			IProblem.FieldComparisonYieldsFalse);
	static final Set<Integer> PARAM_REDEFINED = Set.of(
			IProblem.IllegalParameterNullityRedefinition,
			IProblem.IllegalDefinitionToNonNullParameter,
			IProblem.IllegalRedefinitionToNonNullParameter);
	static final Set<Integer> DEREFERENCE = Set.of(
			IProblem.NullableFieldReference,
			IProblem.DereferencingNullableExpression,
			IProblem.ArrayReferencePotentialNullReference,
			IProblem.PotentialNullExpressionReference,
			IProblem.NullExpressionReference,
			IProblem.PotentialNullLocalVariableReference,
			IProblem.NullLocalVariableReference,
			IProblem.PotentialNullMessageSendReference,
			IProblem.NullUnboxing,
			IProblem.PotentialNullUnboxing);

	void handle(CompilationUnitDeclaration unit, CategorizedProblem p) {
		int id = p.getID();
		String file = new String(unit.getFileName());
		if (unit != this.curUnit) {
			this.curUnit = unit;
			this.curFile = file;
			this.unitIndex = new UnitIndex(unit);
		}
		String site = rel(file) + ":" + p.getSourceLineNumber();
		if (DEREFERENCE.contains(id)) {
			this.sites.add(new Site(rel(file), p.getSourceLineNumber(), name(id), p.getMessage()));
			return;
		}
		String reason = name(id);
		List<Loc> locs;
		this.lastMiss = null;
		this.provRecv = null;
		this.provSources = null;
		this.checkShared = false;
		this.providedTop = PROVIDED.contains(id);
		if (PROVIDED.contains(id)) {
			Recv r = this.unitIndex.find(p.getSourceStart(), p.getSourceEnd());
			if (r == null) { miss("receiver:no-match"); locs = List.of(); }
			else {
				locs = topOnly(r.target().get());
				this.provRecv = r;
			}
		} else if (TYPE_MISMATCH.contains(id)) {
			locs = typeMismatch(p);
		} else if (CHECKED.contains(id)) {
			Expression e = this.unitIndex.comparedAt(p.getSourceStart(), p.getSourceEnd());
			if (e == null) { miss("reference:no-match"); locs = List.of(); }
			else if (id == IProblem.RedundantNullCheckAgainstNonNullType && nameBinding(e) instanceof LocalVariableBinding l) locs = one(declaredLoc(l));
			else {
				locs = valueLocs(e, e.sourceStart, new HashSet<>());
				Set<String> ns = new HashSet<>();
				for (Loc l : locs) if (l != null) ns.add(node(l));
				this.checkShared = ns.size() > 1;
				if (this.checkShared) {
					List<Loc> open = new ArrayList<>();
					for (Loc l : locs) if (l != null && !this.constants.contains(node(l))) open.add(l);
					if (!open.isEmpty()) locs = open;
				}
			}
		} else if (id == IProblem.UninitializedNonNullField || id == IProblem.UninitializedNonNullFieldHintMissingDefault) {
			locs = one(uninitialized(unit, p));
		} else if (PARAM_REDEFINED.contains(id)) {
			ArgumentAt at = new ArgumentAt(p.getSourceStart());
			locs = one(at.find(unit));
			if (at.found != null && at.found.binding != null && at.found.binding.declaringScope instanceof MethodScope ms
					&& ms.referenceContext instanceof AbstractMethodDeclaration md && md.binding != null && md.arguments != null) {
				int k = java.util.Arrays.asList(md.arguments).indexOf(at.found);
				if (k >= 0) this.provSources = quietly(() -> overriddenParams(md.binding, k));
			}
		} else if (id == IProblem.IllegalReturnNullityRedefinition) {
			locs = overridden(unit, p.getSourceStart());
		} else if (id == IProblem.CannotImplementIncompatibleNullness) {
			locs = cannotImplement(unit, p);
		} else {
			this.ignored.merge(reason + "\t" + p.getMessage().replaceAll("'[^']*'", "'_'"), 1, Integer::sum);
			if (System.getenv("NULLFIX_DUMP") != null) this.misses.add(site + "\t" + reason + "\tignored\t" + p.getSourceStart() + "-" + p.getSourceEnd() + "\t" + p.getMessage());
			return;
		}
		this.signals.merge(reason, 1, Integer::sum);
		boolean any = false;
		this.deferring = this.checkShared;
		for (Loc l : locs) {
			Slot s = slot(l);
			if (s != null && (CHECKED.contains(id) || id == IProblem.UninitializedNonNullField || id == IProblem.UninitializedNonNullFieldHintMissingDefault)
					&& SUPPRESS.contains(node(s))) {
				any = true;
				continue;
			}
			if (s != null) {
				record(s, reason, site);
				provenance(id, reason, s, site);
				any = true;
			}
		}
		this.deferring = false;
		if (!any) {
			this.misses.add(site + "\t" + reason + "\t" + this.lastMiss + "\t" + p.getSourceStart() + "-" + p.getSourceEnd() + "\t" + p.getMessage());
			miss("unresolved:" + reason);
		}
	}

	/** Why the warning {@code id} makes {@code target} nullable: a root fact, or an edge from each nullable declaration it comes from. */
	void provenance(int id, String reason, Slot target, String site) {
		String t = node(target);
		List<Loc> srcs = List.of();
		String root;
		if (CHECKED.contains(id)) {
			root = this.checkShared ? "check-shared" : "check";
		} else if (id == IProblem.UninitializedNonNullField || id == IProblem.UninitializedNonNullFieldHintMissingDefault) {
			root = "uninit";
		} else if (id == IProblem.RequiredNonNullButProvidedNull) {
			root = "null";
		} else if (PROVIDED.contains(id) && this.provRecv != null) {
			Expression e = this.provRecv.e();
			srcs = nullableSources(() -> valueLocs(e, e.sourceStart, new HashSet<>()));
			root = "potential";
		} else if (TYPE_MISMATCH.contains(id) && this.provRecv != null) {
			Recv r = this.provRecv;
			srcs = nullableSources(() -> {
				List<Loc> all = new ArrayList<>(typedLocs(r.e()));
				all.addAll(r.target().get());
				return all;
			});
			root = "type";
		} else if (this.provSources != null) {
			srcs = nullableSources(() -> this.provSources);
			root = PARAM_REDEFINED.contains(id) ? "override-legacy" : "override";
		} else {
			root = "other:" + reason;
		}
		boolean any = false;
		String rel = "";
		if (LEVELS) {
			List<Loc> tops = new ArrayList<>(srcs);
			if (this.provRecv != null) tops.addAll(quietly(() -> {
				List<Loc> all = new ArrayList<>(this.provRecv.target().get());
				all.addAll(typedLocs(this.provRecv.e()));
				return all;
			}));
			if (this.provSources != null) tops.addAll(this.provSources);
			rel = relLevel(target.descr(), tops);
		}
		for (Loc s : srcs) {
			if (LEVELS && !nullable(typeAt(s.type(), rel))) continue;
			String n = LEVELS ? node(s, rel) : node(s);
			if (n.equals(t)) continue;
			edge(n, t, reason);
			any = true;
		}
		if (!any) fact(t, root, site);
	}

	/** Every source parameter {@code i} of a method {@code m} overrides. */
	List<Loc> overriddenParams(MethodBinding m, int i) {
		List<Loc> out = new ArrayList<>();
		Set<ReferenceBinding> seen = new HashSet<>();
		List<ReferenceBinding> todo = new ArrayList<>();
		todo.add(m.declaringClass);
		while (!todo.isEmpty()) {
			ReferenceBinding t = todo.remove(todo.size() - 1);
			if (t == null || !seen.add(t)) continue;
			if (t != m.declaringClass) {
				for (MethodBinding o : t.getMethods(m.selector)) {
					if (o.parameters.length != m.parameters.length || i >= o.parameters.length) continue;
					boolean same = true;
					for (int k = 0; k < o.parameters.length && same; k++)
						same = TypeBinding.equalsEquals(o.parameters[k].erasure(), m.parameters[k].erasure());
					if (same) {
						Loc l = paramLoc(o.original(), i);
						if (l != null) out.add(l);
					}
				}
			}
			todo.add(t.superclass());
			ReferenceBinding[] is = t.superInterfaces();
			if (is != null) for (ReferenceBinding x : is) todo.add(x);
		}
		return out;
	}

	/** The extra compile: every flow into a nullable declaration from a nullable one is an edge, warned or not. */
	void edgePass(CompilationUnitDeclaration unit) {
		this.curUnit = unit;
		this.curFile = new String(unit.getFileName());
		this.quiet = true;
		try {
			this.unitIndex = new UnitIndex(unit);
		} catch (RuntimeException e) {
			this.quiet = false;
			return;
		}
		String file = this.curFile;
		for (Recv r : this.unitIndex.receiving) {
			trust(r, file);
			List<Loc> tgts = nullableSources(r.target());
			if (tgts.isEmpty()) continue;
			String site = rel(file) + ":" + lineOf(file, r.e().sourceStart);
			if (r.e() instanceof NullLiteral) {
				for (Loc t : tgts) fact(node(t), "null", site);
				continue;
			}
			// A null literal or an array slot behind a cast, a conditional or a local's reaching definition: no
			// declaration carries it, so it is a root of its own.
			for (String k : quietly(() -> literalSources(r.e(), r.e().sourceStart, new HashSet<>())))
				for (Loc t : tgts) fact(node(t), k, site);
			List<Loc> srcs = nullableSources(() -> {
				List<Loc> all = new ArrayList<>(valueLocs(r.e(), r.e().sourceStart, new HashSet<>()));
				all.addAll(typedLocs(r.e()));
				return all;
			});
			for (Loc t : tgts)
				for (Loc s : srcs)
					flowEdges(s, t, "flow");
		}
		for (MessageSend m : this.unitIndex.copies)
			for (Loc s : nullableSources(() -> components(m.arguments[0])))
				for (Loc t : nullableSources(() -> components(m.arguments[2]))) flowEdges(s, t, "arraycopy");
		// A null check is a root only where ecj called it redundant in a round: on the fixed point
		// a check on a local reaches every definition, the null one's neighbours too.
		unit.traverse(new ASTVisitor() {
			String member;
			boolean ctor;

			void method(AbstractMethodDeclaration md) {
				this.member = md.binding == null ? "?" : readable(md.binding);
				this.ctor = md.isConstructor();
				MethodBinding m = md.binding;
				if (m == null || m.parameters == null) return;
				for (int i = 0; i < m.parameters.length; i++) {
					if (!nullableAnywhere(m.parameters[i])) continue;
					Loc me = paramLoc(m, i);
					if (me == null) continue;
					final int k = i;
					for (Loc o : nullableSources(() -> overriddenParams(m, k))) flowEdges(o, me, "override-param");
				}
				if (m.returnType != null && nullableAnywhere(m.returnType) && !m.isConstructor()) {
					Loc me = returnLoc(m);
					if (me != null)
						for (Loc o : nullableSources(() -> overriddenReturns(m, m.declaringClass))) flowEdges(me, o, "override-return");
				}
			}

			@Override public boolean visit(MethodDeclaration md, ClassScope s) { method(md); return true; }
			@Override public boolean visit(ConstructorDeclaration md, ClassScope s) { method(md); return true; }
			@Override public boolean visit(FieldDeclaration f, MethodScope s) {
				this.member = "<init " + new String(f.name) + ">";
				this.ctor = false;
				if (f.initialization != null && f.binding != null) write(f.binding, null, f.initialization, f.sourceStart);
				return true;
			}
			@Override public boolean visit(Assignment a, BlockScope s) {
				if (nameBinding(a.lhs) instanceof FieldBinding fb) write(fb, a.lhs, a.expression, a.sourceStart);
				return true;
			}

			void write(FieldBinding fb, Expression lhs, Expression value, int at) {
				FieldBinding o = fb.original();
				Loc l = fieldLoc(o);
				if (l == null) return;
				String v = value instanceof NullLiteral ? "null" : value instanceof AllocationExpression ? "new" : "value";
				String where = lhs == null ? "initializer" : this.ctor && ownWrite(lhs) ? "constructor" : afterNew(lhs, at) ? "after-new" : "method";
				NullFix.this.writes.add(node(l) + "\t" + rel(file) + ":" + lineOf(file, at) + "\t" + this.member + "\t" + where + "\t" + v);
			}

			/** {@code f = v} or {@code this.f = v}: the object under construction. */
			boolean ownWrite(Expression lhs) {
				return lhs instanceof SingleNameReference || lhs instanceof FieldReference fr && fr.receiver instanceof ThisReference;
			}

			/** {@code x.f = v} where every definition of the local {@code x} reaching it allocates. */
			boolean afterNew(Expression lhs, int at) {
				LocalVariableBinding x = null;
				if (lhs instanceof FieldReference fr && nameBinding(fr.receiver) instanceof LocalVariableBinding lv) x = lv;
				else if (lhs instanceof QualifiedNameReference q && q.binding instanceof LocalVariableBinding lv
						&& q.otherBindings != null && q.otherBindings.length == 1) x = lv;
				if (x == null) return false;
				List<Def> ds = NullFix.this.unitIndex.reaching(x, at);
				if (ds.isEmpty()) return false;
				for (Def d : ds)
					if (!(d.value() instanceof AllocationExpression)) return false;
				return true;
			}
		}, unit.scope);
		this.quiet = false;
	}

	/**
	 * The flows the analysis TRUSTS: every flow between declarations, nullable or not, and every array slot that
	 * flows into one. {@code @NonNullByDefault} takes an array component as non-null, so a declaration whose
	 * writes come from a slot is non-null only on the analysis' word.
	 */
	void trust(Recv r, String file) {
		List<Loc> tgts;
		try {
			tgts = quietly(r.target());
		} catch (RuntimeException e) {
			return;
		}
		if (tgts.isEmpty()) return;
		String site = rel(file) + ":" + lineOf(file, r.e().sourceStart);
		Set<String> lits;
		List<Loc> srcs;
		try {
			lits = quietly(() -> literalSources(r.e(), r.e().sourceStart, new HashSet<>()));
			srcs = r.e() instanceof NullLiteral ? List.of() : quietly(() -> valueLocs(r.e(), r.e().sourceStart, new HashSet<>()));
		} catch (RuntimeException e) {
			return;
		}
		for (Loc t : tgts) {
			if (t == null) continue;
			if (lits.contains("element")) this.trustFacts.add(node(t) + "\telement\t" + site);
			for (Loc s : srcs)
				if (s != null && !node(s).equals(node(t))) this.trustEdges.add(node(s) + "\t" + node(t));
		}
	}

	/** A top-level mismatch: a local's own nullness is flow-inferred, so it is never a slot. */
	List<Loc> topOnly(List<Loc> ls) {
		List<Loc> out = new ArrayList<>();
		for (Loc l : ls) {
			if ("local".equals(l.kind()) && l.dim() == 0) miss("receiver:local");
			else out.add(l);
		}
		return out;
	}

	/** A type-annotation mismatch: the receiver's positions the value makes nullable, else the value's positions the receiver requires nullable, else the top. */
	List<Loc> typeMismatch(CategorizedProblem p) {
		Recv r = this.unitIndex.find(p.getSourceStart(), p.getSourceEnd());
		if (r == null) { miss("receiver:no-match"); return List.of(); }
		this.provRecv = r;
		List<Loc> recv = r.target().get();
		List<Loc> out = new ArrayList<>();
		for (Loc l : recv) diff(l, r.e().resolvedType, out, true);
		if (!out.isEmpty()) return topOnly(out);
		for (Loc v : typedLocs(r.e()))
			for (Loc l : recv) diff(v, l.type(), out, false);
		if (!out.isEmpty()) return out;
		List<Loc> tops = new ArrayList<>();
		for (Loc l : recv) {
			if (flat(l.type()) || flat(r.e().resolvedType)) tops.add(l);
			else miss("mismatch:unlocated");
		}
		return topOnly(tops);
	}

	void record(Slot s, String reason, String site) {
		if (s.offset() < 0) {
			miss("already-nullable:" + reason);
			return;
		}
		(this.deferring ? this.deferredFindings : this.findings).putIfAbsent(s.key(), new Finding(s, reason, site));
	}

	/** A round whose only findings are shared checks takes them; otherwise they wait (and come back if still redundant). */
	void settleDeferred() {
		if (!this.findings.isEmpty() || this.deferredFindings.isEmpty()) return;
		this.findings.putAll(this.deferredFindings);
		this.facts.addAll(this.deferredFacts);
	}

	/** The method parameter whose declaration holds {@code start}. */
	final class ArgumentAt extends ASTVisitor {
		final int start;
		Argument found;

		ArgumentAt(int start) {
			this.start = start;
		}

		Loc find(CompilationUnitDeclaration unit) {
			unit.traverse(this, unit.scope);
			if (this.found == null || this.found.binding == null) { miss("argument:no-match"); return null; }
			return declaredLoc(this.found.binding);
		}

		void at(Argument a) {
			if (a.declarationSourceStart <= this.start && this.start <= a.declarationSourceEnd) this.found = a;
		}

		@Override public boolean visit(Argument a, BlockScope s) { at(a); return true; }
		@Override public boolean visit(Argument a, ClassScope s) { at(a); return true; }
	}

	/** The innermost method declaration holding {@code start}. */
	static final class MethodAt extends ASTVisitor {
		final int start;
		MethodDeclaration found;

		MethodAt(int start) {
			this.start = start;
		}

		@Override public boolean visit(MethodDeclaration m, ClassScope s) {
			if (m.declarationSourceStart <= this.start && this.start <= m.declarationSourceEnd) this.found = m;
			return true;
		}
	}

	/** The innermost type declaration holding {@code start}. */
	static final class TypeAt extends ASTVisitor {
		final int start;
		TypeDeclaration found;

		TypeAt(int start) {
			this.start = start;
		}

		boolean at(TypeDeclaration t) {
			if (t.declarationSourceStart <= this.start && this.start <= t.declarationSourceEnd) this.found = t;
			return true;
		}

		@Override public boolean visit(TypeDeclaration t, CompilationUnitScope s) { return at(t); }
		@Override public boolean visit(TypeDeclaration t, ClassScope s) { return at(t); }
		@Override public boolean visit(TypeDeclaration t, BlockScope s) { return at(t); }
	}

	Loc uninitialized(CompilationUnitDeclaration unit, CategorizedProblem p) {
		TypeAt v = new TypeAt(p.getSourceStart());
		unit.traverse(v, unit.scope);
		String[] args = p.getArguments();
		if (v.found == null || v.found.binding == null || args.length == 0) { miss("uninitialized:no-type"); return null; }
		FieldBinding f = v.found.binding.getField(args[args.length - 1].toCharArray(), true);
		if (f == null) { miss("uninitialized:no-field"); return null; }
		return fieldLoc(f);
	}

	/** Every source method {@code m} overrides or implements (same selector, same parameter erasures). */
	List<Loc> overriddenReturns(MethodBinding m, ReferenceBinding from) {
		Set<ReferenceBinding> seen = new HashSet<>();
		List<ReferenceBinding> todo = new ArrayList<>();
		todo.add(from);
		List<Loc> out = new ArrayList<>();
		while (!todo.isEmpty()) {
			ReferenceBinding t = todo.remove(todo.size() - 1);
			if (t == null || !seen.add(t)) continue;
			if (t != m.declaringClass) {
				for (MethodBinding o : t.getMethods(m.selector)) {
					if (o.parameters.length != m.parameters.length) continue;
					boolean same = true;
					for (int i = 0; i < o.parameters.length && same; i++)
						same = TypeBinding.equalsEquals(o.parameters[i].erasure(), m.parameters[i].erasure());
					if (same) {
						MethodBinding oo = o.original();
						List<Loc> viaSuper = new ArrayList<>();
						if (methodDecl(oo) == null) {
							for (TypeVariableBinding tv : oo.declaringClass.typeVariables()) {
								List<List<Integer>> rp = new ArrayList<>();
								paths(oo.returnType, tv, new ArrayList<>(), rp);
								for (List<Integer> r : rp) {
									TypeBinding x = r.isEmpty() ? m.returnType : at(m.returnType, oo.returnType, r);
									if (nullable(x)) viaSuper.addAll(supertypeArguments(from, oo.declaringClass, tv));
								}
							}
						}
						if (!viaSuper.isEmpty()) out.addAll(viaSuper);
						else {
							Loc l = returnLoc(o);
							if (l != null) out.add(l);
						}
					}
				}
			}
			todo.add(t.superclass());
			ReferenceBinding[] is = t.superInterfaces();
			if (is != null) for (ReferenceBinding i : is) todo.add(i);
		}
		return out;
	}

	/** Where the source type {@code from} (or a source supertype) substitutes {@code tv} of {@code c} in its {@code extends} / {@code implements}. */
	List<Loc> supertypeArguments(ReferenceBinding from, ReferenceBinding c, TypeVariableBinding tv) {
		List<Loc> out = new ArrayList<>();
		for (ReferenceBinding t = from; t != null; t = t.superclass()) {
			if (!(t instanceof SourceTypeBinding st) || st.scope == null || st.scope.referenceContext == null) continue;
			TypeDeclaration td = st.scope.referenceContext;
			String file = fileOf(st);
			List<TypeReference> refs = new ArrayList<>();
			if (td.superclass != null) refs.add(td.superclass);
			if (td.superInterfaces != null) refs.addAll(java.util.Arrays.asList(td.superInterfaces));
			if (td.allocation != null && td.allocation.type != null) {
				if (td.allocation.type instanceof ParameterizedSingleTypeReference d && d.typeArguments != null && d.typeArguments.length == 0) {
					// a diamond: the arguments come from where the allocation goes
					Supplier<List<Loc>> target = this.unitIndex == null ? null : this.unitIndex.recvOf.get(td.allocation);
					if (target != null) {
						for (Loc l : target.get()) {
							Loc a = mapTypeVariable(l, c, tv);
							if (a != null) out.add(a);
						}
					}
				} else {
					refs.add(td.allocation.type);
				}
			}
			for (TypeReference r : refs) {
				if (r.resolvedType instanceof ReferenceBinding rb && rb.findSuperTypeOriginatingFrom(c.erasure()) != null) {
					Loc l = loc(r, -1, rb, file, "super", new String(st.readableName()) + " extends " + new String(rb.readableName()), false);
					if (l == null) continue;
					TypeBinding sup = rb.findSuperTypeOriginatingFrom(c.erasure());
					if (TypeBinding.equalsEquals(rb.erasure(), c.erasure())) {
						Loc a = typeArg(l, tv.rank, false);
						if (a != null) out.add(a);
					} else if (sup instanceof ParameterizedTypeBinding) {
						miss("super:indirect");
					}
				}
			}
			if (!out.isEmpty()) return out;
		}
		miss("super:none");
		return out;
	}

	/** An override returns {@code @Nullable}: every method it overrides must too. */
	List<Loc> overridden(CompilationUnitDeclaration unit, int start) {
		MethodAt v = new MethodAt(start);
		unit.traverse(v, unit.scope);
		if (v.found == null || v.found.binding == null) { miss("override:no-method"); return List.of(); }
		List<Loc> out = overriddenReturns(v.found.binding, v.found.binding.declaringClass);
		this.provSources = quietly(() -> one(returnLoc(v.found.binding)));
		if (out.isEmpty()) miss("override:none-source");
		return out;
	}

	static final java.util.regex.Pattern CANNOT_IMPLEMENT = java.util.regex.Pattern.compile("The method (?:@\\w+ )?\\S+ (\\w+)\\(");

	/** An inherited {@code @Nullable} return meets an interface's {@code @NonNull} one: the interface's becomes {@code @Nullable}. */
	List<Loc> cannotImplement(CompilationUnitDeclaration unit, CategorizedProblem p) {
		java.util.regex.Matcher mm = CANNOT_IMPLEMENT.matcher(p.getMessage());
		TypeAt v = new TypeAt(p.getSourceStart());
		unit.traverse(v, unit.scope);
		if (!mm.find() || v.found == null || v.found.binding == null) { miss("implement:no-type"); return List.of(); }
		char[] selector = mm.group(1).toCharArray();
		List<Loc> out = new ArrayList<>();
		for (ReferenceBinding t = v.found.binding; t != null; t = t.superclass()) {
			for (MethodBinding m : t.getMethods(selector)) {
				if (nullable(m.returnType)) {
					out.addAll(overriddenReturns(m, v.found.binding));
					if (this.provSources == null) this.provSources = new ArrayList<>();
					Loc r = quietly(() -> returnLoc(m));
					if (r != null) this.provSources.add(r);
				}
			}
		}
		if (out.isEmpty()) miss("implement:none-source");
		return out;
	}

	// ---- one compile ----

	void compile(String[] options) {
		StringWriter sink = new StringWriter();
		Main main = new Main(new PrintWriter(sink), new PrintWriter(sink), false, null, null);
		String[] argv = new String[options.length + 1];
		System.arraycopy(options, 0, argv, 0, options.length);
		argv[options.length] = this.srcDir.toString();
		main.configure(argv);
		ICompilerRequestor requestor = (CompilationResult result) -> { /* class files dropped */ };
		Compiler compiler = new Compiler(main.getLibraryAccess(), main.getHandlingPolicy(),
				new CompilerOptions(main.options), requestor, main.getProblemFactory()) {
			@Override
			protected void beginToCompile(ICompilationUnit[] sourceUnits) {
				super.beginToCompile(sourceUnits);
				for (int i = 0; i < this.totalUnits; i++) index(this.unitsToProcess[i]);
			}

			@Override
			public void process(CompilationUnitDeclaration unit, int i) {
				super.process(unit, i);
				if (NullFix.this.edgesMode) {
					edgePass(unit);
					return;
				}
				CategorizedProblem[] ps = unit.compilationResult.getAllProblems();
				Set<Integer> nullAt = new HashSet<>();
				if (ps != null) for (CategorizedProblem p : ps) {
					if (p.getID() == IProblem.RequiredNonNullButProvidedNull) nullAt.add(p.getSourceStart());
					handle(unit, p);
				}
				nestedNulls(unit, nullAt);
				arraycopies(unit);
			}
		};
		compiler.useSingleThread = true;
		// The directory's order would decide which of two positions takes a finding.
		ICompilationUnit[] units = main.getCompilationUnits();
		java.util.Arrays.sort(units, java.util.Comparator.comparing(u -> new String(u.getFileName())));
		compiler.compile(units);
	}

	/**
	 * JDT does not check a `null` literal two conditionals deep against its target
	 * (`return b ? x : c ? y : null;`, `m(b ? x : c ? y : null)`: no warning; `probe-syn/`):
	 * each such literal it did not report is handled as the `RequiredNonNullButProvidedNull` it misses.
	 */
	void nestedNulls(CompilationUnitDeclaration unit, Set<Integer> nullAt) {
		if (unit != this.curUnit) {
			this.curUnit = unit;
			this.curFile = new String(unit.getFileName());
			this.unitIndex = new UnitIndex(unit);
		}
		int[] ends = unit.compilationResult.getLineSeparatorPositions();
		for (Expression n : this.unitIndex.nestedNull) {
			if (nullAt.contains(n.sourceStart) || this.unitIndex.find(n.sourceStart, n.sourceEnd) == null) continue;
			int line = org.eclipse.jdt.internal.compiler.util.Util.getLineNumber(n.sourceStart, ends, 0, ends.length - 1);
			this.nestedNullSignals++;
			handle(unit, new org.eclipse.jdt.internal.compiler.problem.DefaultProblem(unit.getFileName(),
					"nested conditional null (JDT does not check it)", IProblem.RequiredNonNullButProvidedNull, new String[0],
					org.eclipse.jdt.internal.compiler.problem.ProblemSeverities.Warning, n.sourceStart, n.sourceEnd, line, 0));
		}
	}

	int nestedNullSignals;

	/** Writes every finding's annotation; answers how many were written. */
	int apply() throws IOException {
		Map<String, List<Slot>> byFile = new TreeMap<>();
		for (Finding f : this.findings.values()) byFile.computeIfAbsent(f.slot().file(), k -> new ArrayList<>()).add(f.slot());
		int n = 0;
		for (Map.Entry<String, List<Slot>> e : byFile.entrySet()) {
			StringBuilder c = new StringBuilder(content(e.getKey()));
			List<Slot> slots = e.getValue();
			slots.sort((a, b) -> Integer.compare(b.offset(), a.offset()));
			int last = -1;
			for (Slot s : slots) {
				if (s.offset() == last) continue;
				c.insert(s.offset(), s.text());
				last = s.offset();
				n++;
			}
			if (c.indexOf(IMPORT.trim()) < 0) {
				int pkg = c.indexOf("\npackage ");
				pkg = pkg < 0 ? (c.indexOf("package ") == 0 ? 0 : -1) : pkg + 1;
				if (pkg < 0) throw new IllegalStateException("no package line: " + e.getKey());
				int semi = c.indexOf(";", pkg);
				c.insert(semi + 1, IMPORT);
			}
			Files.writeString(Path.of(e.getKey()), c, StandardCharsets.UTF_8);
		}
		return n;
	}

	public static void main(String[] args) throws IOException {
		Path src = Path.of(args[0]).toAbsolutePath().normalize();
		Path out = Path.of(args[1]);
		int maxRounds = Integer.parseInt(args[2]);
		String[] options = java.util.Arrays.copyOfRange(args, 3, args.length);
		Files.createDirectories(out);
		try (PrintWriter decls = new PrintWriter(Files.newBufferedWriter(out.resolve("nullable.tsv")));
				PrintWriter rounds = new PrintWriter(Files.newBufferedWriter(out.resolve("rounds.tsv")))) {
			decls.println("round\tkind\tdeclaration\tfile\tline\treason\tsite");
			rounds.println("round\tnew_nullable\tsignals\tunresolved\tdereference_sites\tseconds");
			Set<String> facts = new LinkedHashSet<>();
			Set<String> edges = new LinkedHashSet<>();
			for (int round = 1; round <= maxRounds; round++) {
				long t0 = System.currentTimeMillis();
				NullFix nf = new NullFix(src);
				nf.round = round;
				nf.compile(options);
				nf.settleDeferred();
				facts.addAll(nf.facts);
				edges.addAll(nf.edges);
				int signals = nf.signals.values().stream().mapToInt(Integer::intValue).sum();
				int unresolved = nf.unresolved.values().stream().mapToInt(Integer::intValue).sum();
				for (Finding f : nf.findings.values()) {
					Slot s = f.slot();
					decls.println(round + "\t" + s.kind() + "\t" + s.descr() + "\t" + nf.rel(s.file()) + "\t" + s.line()
							+ "\t" + f.reason() + "\t" + f.site());
				}
				int written = nf.apply();
				long secs = (System.currentTimeMillis() - t0) / 1000;
				rounds.println(round + "\t" + written + "\t" + signals + "\t" + unresolved + "\t" + nf.sites.size() + "\t" + secs);
				rounds.flush();
				decls.flush();
				System.out.println("round " + round + ": +" + written + " @Nullable, signals " + signals + " (nested-null " + nf.nestedNullSignals + ", arraycopy " + nf.arraycopySignals + ")"
						+ ", unresolved " + unresolved + ", dereference sites " + nf.sites.size() + " (" + secs + " s)");
				if (written == 0 || round == maxRounds) {
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("unresolved.tsv")))) {
						w.println("count\twhy");
						nf.unresolved.forEach((k, v) -> w.println(v + "\t" + k));
					}
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("unresolved_sites.tsv")))) {
						w.println("site\tproblem\twhy\trange\tmessage");
						nf.misses.forEach(w::println);
					}
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("ignored.tsv")))) {
						w.println("count\tproblem\tmessage");
						nf.ignored.forEach((k, v) -> w.println(v + "\t" + k));
					}
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("signals.tsv")))) {
						w.println("count\tproblem");
						nf.signals.forEach((k, v) -> w.println(v + "\t" + k));
					}
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("dereferences.tsv")))) {
						w.println("file\tline\tproblem\tmessage");
						for (Site s : nf.sites) w.println(s.file() + "\t" + s.line() + "\t" + s.id() + "\t" + s.message());
					}
					if (written == 0) {
						long t1 = System.currentTimeMillis();
						NullFix fin = new NullFix(src);
						fin.edgesMode = true;
						fin.compile(options);
						facts.addAll(fin.facts);
						edges.addAll(fin.edges);
						try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("writes.tsv")))) {
							w.println("file\tkind\tdeclaration\tsite\tmember\twhere\tvalue");
							fin.writes.forEach(w::println);
						}
						try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("trust_edges.tsv")))) {
							w.println("src_file\tsrc_kind\tsrc_declaration\tfile\tkind\tdeclaration");
							fin.trustEdges.forEach(w::println);
						}
						try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("trust_facts.tsv")))) {
							w.println("file\tkind\tdeclaration\tfact\tsite");
							fin.trustFacts.forEach(w::println);
						}
						System.out.println("edges pass: " + edges.size() + " edges, " + facts.size() + " facts ("
								+ (System.currentTimeMillis() - t1) / 1000 + " s)");
					}
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("facts.tsv")))) {
						w.println("round\tfile\tkind\tdeclaration\tfact\tsite");
						facts.forEach(w::println);
					}
					try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("edges.tsv")))) {
						w.println("src_file\tsrc_kind\tsrc_declaration\tfile\tkind\tdeclaration\thow");
						edges.forEach(w::println);
					}
					break;
				}
			}
		}
	}
}
