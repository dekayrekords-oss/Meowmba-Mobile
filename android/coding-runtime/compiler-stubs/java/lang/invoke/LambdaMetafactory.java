package java.lang.invoke;

/**
 * Compile-time linkage for ECJ's Java 8 lambda emission. D8 rewrites the lambdas
 * before installation and the stub is never part of a generated app.
 */
public final class LambdaMetafactory {
    private LambdaMetafactory() {}

    public static CallSite metafactory(MethodHandles.Lookup caller, String name, MethodType invokedType,
        MethodType signature, MethodHandle implementation, MethodType instantiatedType) {
        throw new UnsupportedOperationException();
    }

    public static CallSite altMetafactory(MethodHandles.Lookup caller, String name, MethodType invokedType,
        Object... arguments) {
        throw new UnsupportedOperationException();
    }
}
