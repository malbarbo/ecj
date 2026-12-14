package nested;
import java.nio.file.*;
import java.util.*;
import org.eclipse.jdt.internal.compiler.*;
import org.eclipse.jdt.internal.compiler.ast.*;
import org.eclipse.jdt.internal.compiler.batch.CompilationUnit;
import org.eclipse.jdt.internal.compiler.impl.CompilerOptions;
import org.eclipse.jdt.internal.compiler.lookup.*;
import org.eclipse.jdt.internal.compiler.parser.Parser;
import org.eclipse.jdt.internal.compiler.problem.*;
import org.eclipse.jdt.internal.compiler.util.Util;

/** Lists conditional expressions nested in a conditional's branch whose own branch is `null`. */
public class NestedNull {
	static boolean hasNullBranch(Expression e) {
		while (e instanceof ConditionalExpression c) {
			if (c.valueIfTrue instanceof NullLiteral || c.valueIfFalse instanceof NullLiteral) return true;
			if (hasNullBranch(c.valueIfTrue)) return true;
			e = c.valueIfFalse;
		}
		return false;
	}
	public static void main(String[] a) throws Exception {
		CompilerOptions o = new CompilerOptions(Map.of(CompilerOptions.OPTION_Source, "17", CompilerOptions.OPTION_Compliance, "17"));
		ProblemReporter r = new ProblemReporter(DefaultErrorHandlingPolicies.proceedWithAllProblems(), o, new DefaultProblemFactory());
		List<Path> files;
		try (var s = Files.walk(Path.of(a[0]))) { files = s.filter(p -> p.toString().endsWith(".java")).sorted().toList(); }
		for (Path p : files) {
			Parser parser = new Parser(r, false);
			CompilationUnit cu = new CompilationUnit(null, p.toString(), "UTF-8");
			CompilationResult res = new CompilationResult(cu, 0, 0, 1000);
			CompilationUnitDeclaration unit = parser.parse(cu, res);
			if (unit == null || unit.types == null) continue;
			int[] ends = res.getLineSeparatorPositions();
			unit.traverse(new ASTVisitor() {
				@Override public boolean visit(ConditionalExpression c, BlockScope s) {
					boolean nested = (c.valueIfTrue instanceof ConditionalExpression && hasNullBranch(c.valueIfTrue))
							|| (c.valueIfFalse instanceof ConditionalExpression && hasNullBranch(c.valueIfFalse));
					if (nested) System.out.println(Path.of(a[0]).relativize(p) + ":" + Util.getLineNumber(c.sourceStart, ends, 0, ends.length - 1));
					return true;
				}
			}, (CompilationUnitScope) null);
		}
	}
}
