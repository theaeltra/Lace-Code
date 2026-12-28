# JNI symbols are resolved by class and method name.
-keep class io.github.theaeltra.lacecode.host.NativeHost {
    native <methods>;
}
-keep class io.github.theaeltra.lacecode.editor.NativeEditor {
    native <methods>;
}
-keep class io.github.theaeltra.lacecode.terminal.NativeTerminal {
    native <methods>;
}
