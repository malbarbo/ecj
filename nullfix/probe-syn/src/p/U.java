package p;
import org.eclipse.jdt.annotation.*;
@NonNullByDefault
public class U {
	boolean b;
	void use(Object o) {}
	void l1() { Object x = this.b ? new Object() : this.b ? new Object() : null; x.toString(); }
	void a1() { use(this.b ? new Object() : this.b ? new Object() : null); }
	Object r1() { return this.b ? new Object() : this.b ? new Object() : null; }
	Object r2() { return this.b ? new Object() : (this.b ? new Object() : null); }
}
