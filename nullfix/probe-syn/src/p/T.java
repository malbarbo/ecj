package p;
import org.eclipse.jdt.annotation.*;
@NonNullByDefault
public class T {
	@Nullable Object f;
	boolean b;
	Object m1() { return this.f != null ? this.f : this.b ? this.f = new Object() : null; }
	Object m2() { return this.f != null ? this.f : null; }
	Object m3() { return this.b ? new Object() : null; }
	Object m4() { return this.f != null ? this.f : this.b ? new Object() : null; }
}
