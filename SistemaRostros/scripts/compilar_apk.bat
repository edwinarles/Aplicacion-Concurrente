@echo off
setlocal enabledelayedexpansion
rem Compila la app Android (cliente vigilante movil) SIN Gradle ni Android Studio:
rem solo con el Android SDK (build-tools + platform) y el JDK.
rem Resultado: entrega\VigilanteRostros.apk
cd /d "%~dp0.."

set "SDK=%ANDROID_HOME%"
if "%SDK%"=="" set "SDK=%ANDROID_SDK_ROOT%"
if "%SDK%"=="" set "SDK=%LOCALAPPDATA%\Android\Sdk"
if not exist "%SDK%\build-tools" (
  echo No se encontro el Android SDK. Defina ANDROID_HOME con la ruta del SDK.
  exit /b 1
)
for /f "delims=" %%d in ('dir /b /ad /o:n "%SDK%\build-tools"') do set "BT=%SDK%\build-tools\%%d"
for /f "delims=" %%d in ('dir /b /ad /o:n "%SDK%\platforms"') do set "PLAT=%SDK%\platforms\%%d"
set "AJAR=%PLAT%\android.jar"
echo build-tools: %BT%
echo plataforma:  %PLAT%

set "B=android\build"
if exist "%B%" rmdir /s /q "%B%"
mkdir "%B%\gen" "%B%\classes" "%B%\dex"
if not exist entrega mkdir entrega

echo [1/6] Recursos (aapt2)
"%BT%\aapt2.exe" compile --dir android\res -o "%B%\res.zip" || exit /b 1
"%BT%\aapt2.exe" link -I "%AJAR%" --manifest android\AndroidManifest.xml --java "%B%\gen" ^
  --min-sdk-version 21 --target-sdk-version 34 -o "%B%\sin_firmar.apk" "%B%\res.zip" || exit /b 1

echo [2/6] Java (javac, nivel Java 8)
if exist "%B%\fuentes.txt" del "%B%\fuentes.txt"
for /r android\src %%f in (*.java) do (
  set "p=%%f"
  echo "!p:\=/!">> "%B%\fuentes.txt"
)
for /r "%B%\gen" %%f in (*.java) do (
  set "p=%%f"
  echo "!p:\=/!">> "%B%\fuentes.txt"
)
javac -source 8 -target 8 -bootclasspath "%AJAR%" -encoding UTF-8 -Xlint:-options -d "%B%\classes" @"%B%\fuentes.txt" || exit /b 1
jar cf "%B%\classes.jar" -C "%B%\classes" . || exit /b 1

echo [3/6] Dalvik (d8)
call "%BT%\d8.bat" --release --min-api 21 --lib "%AJAR%" --output "%B%\dex" "%B%\classes.jar" || exit /b 1

echo [4/6] Empaquetar classes.dex
pushd "%B%\dex"
"%BT%\aapt.exe" add ..\sin_firmar.apk classes.dex >nul || (popd & exit /b 1)
popd

echo [5/6] Alinear (zipalign)
"%BT%\zipalign.exe" -f -p 4 "%B%\sin_firmar.apk" "%B%\alineado.apk" || exit /b 1

echo [6/6] Firmar (apksigner)
if not exist android\firma.keystore (
  keytool -genkeypair -keystore android\firma.keystore -storepass vigilante -keypass vigilante ^
    -alias vigilante -keyalg RSA -keysize 2048 -validity 10000 ^
    -dname "CN=Vigilante Rostros, OU=CC4P1, C=PE" || exit /b 1
)
call "%BT%\apksigner.bat" sign --ks android\firma.keystore --ks-pass pass:vigilante --key-pass pass:vigilante ^
  --ks-key-alias vigilante --v4-signing-enabled false --out entrega\VigilanteRostros.apk "%B%\alineado.apk" || exit /b 1
call "%BT%\apksigner.bat" verify entrega\VigilanteRostros.apk || exit /b 1

echo.
echo APK listo: entrega\VigilanteRostros.apk
