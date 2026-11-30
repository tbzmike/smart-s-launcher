package fr.neamar.kiss;
/** Production has no install method and never substitutes root command execution. */
final class RootCommandTestTransport {
    private RootCommandTestTransport(){}
    static java.util.function.Function<String,String> get(){return null;}
}
