# Правила R8 для CamTether.
# Отражения, сериализации по именам классов и JNI в приложении нет: хватает правил по умолчанию
# (proguard-android-optimize.txt) и тех, что поставляются с AndroidX и Compose.
# Номера строк в отчётах о падениях:
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
