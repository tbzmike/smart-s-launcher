package fr.neamar.kiss;
/** Only debug instrumentation can install the actual emulator-root command transport. */
public final class RootCommandTestTransport {
    private RootCommandTestTransport(){}
    private static volatile java.util.function.Function<String,String> transport;
    static java.util.function.Function<String,String> get(){return transport;}
    public static void install(java.util.function.Function<String,String> value){transport=value;}
}
