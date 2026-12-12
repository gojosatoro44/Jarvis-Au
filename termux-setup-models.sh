#!/data/data/com.termux/files/usr/bin/bash
set -e

pkg update -y && pkg install -y wget unzip

ASSETS_DIR="/storage/emulated/0/AndroidIDEProjects/JarvisAssistant/app/src/main/assets"
mkdir -p "$ASSETS_DIR"
cd "$ASSETS_DIR"

echo "Downloading Offline Indian English Model (~40 MB)..."
wget -q --show-progress https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip
unzip -q vosk-model-small-en-in-0.4.zip
rm -rf model-en-in
mv vosk-model-small-en-in-0.4 model-en-in
cat /proc/sys/kernel/random/uuid > model-en-in/uuid
rm vosk-model-small-en-in-0.4.zip

echo "Downloading Offline Hindi Model (~42 MB)..."
wget -q --show-progress https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip
unzip -q vosk-model-small-hi-0.22.zip
rm -rf model-hi
mv vosk-model-small-hi-0.22 model-hi
cat /proc/sys/kernel/random/uuid > model-hi/uuid
rm vosk-model-small-hi-0.22.zip

echo "Done! Offline Hindi & English speech models installed into AndroidIDE assets."
