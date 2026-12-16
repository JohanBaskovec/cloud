# Libraries bring their own rules. Keep readable stack traces in crash logs.
-keepattributes SourceFile,LineNumberTable
# zxcvbn reads its word lists and messages next to its classes: keep their names.
-keep class com.nulabinc.zxcvbn.** { *; }
