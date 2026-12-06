#!/bin/sh
# Sulo: Ubuntu set up for games, once, right after it is installed. Run by the app as root in
# its terminal (the Developer screen) in place of lampara's user-setup.sh, and asks nothing:
#   1. the packages games need (sulo/launch/packages.txt, in the bundle);
#   2. the player: a normal user, no password (the app does what needs root);
#   3. sulo itself, from the bundle the app copied to /.lampara/sulo-bundle.tar, to ~/sulo.
# The user is recorded in /etc/lampara/user last: a setup that stops (no network) runs again
# the next time, from the start.
set -e
bold() { printf '\033[1m%s\033[0m\n' "$*"; }
name=player
bundle=/.lampara/sulo-bundle.tar

bold "Setting up Sulo"
[ -f "$bundle" ] || { echo "The app's sulo bundle is missing ($bundle)."; exit 1; }

echo
bold "1/3 Game packages"
packages=$(tar -xOf "$bundle" sulo/launch/packages.txt | sed 's/#.*//' | tr -s ' \n' ' ')
export DEBIAN_FRONTEND=noninteractive
apt-get update -q
apt-get install -y -q --no-install-recommends $packages

echo
bold "2/3 The player"
: > /.lampara/owners   # from now on, the files a user makes are theirs (the runtime, ADR-0013)
if ! grep -q "^$name:" /etc/passwd; then
    useradd -m -s /bin/bash "$name"
fi
home=$(getent passwd "$name" | cut -d: -f6)
# Its own groups, as a desktop user's: sound and video, input for controllers.
for g in audio video input render; do getent group "$g" >/dev/null && usermod -aG "$g" "$name"; done

echo
bold "3/3 Game drivers (sulo)"
rm -rf "$home/sulo.new"
mkdir -p "$home/sulo.new"
tar -xf "$bundle" -C "$home/sulo.new"
# Games installed earlier keep their place; sulo's own files are replaced.
mkdir -p "$home/sulo"
cp -a "$home/sulo.new/sulo/." "$home/sulo/"
rm -rf "$home/sulo.new"
HOME="$home" sh "$home/sulo/launch/setup.sh"
chown -R "$name:$name" "$home"
rm -f "$bundle"

mkdir -p /etc/lampara
echo "$name" > /etc/lampara/user
echo
bold "Sulo is ready. Back to your games."
