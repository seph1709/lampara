#!/bin/sh
# Lampara's desktop: XFCE on rootful Xwayland, shown by the app's own display server (a
# Wayland compositor listening at /tmp/.lampara-display/wayland-0 inside this system).
#
#   desktop.sh install     what the desktop needs, with this system's package manager
#   desktop.sh start W H   the desktop, W x H pixels (the app runs this in the background)
#
# Xwayland runs with -shm: frames go to the app through shared memory (Android gives Linux
# programs no GPU). Only Xwayland talks Wayland; the desktop's programs are X11 clients of it.
RUN=/tmp/.lampara-display

# Runs an install command, and once more if it fails: one slow or broken mirror should not
# end a desktop install (pacman gave up on a mirror "Operation too slow").
again() {
    "$@" && return 0
    echo "desktop: the install failed; trying once more" >&2
    sleep 3
    "$@"
}

case "${1:-}" in
install)
    if command -v apt-get >/dev/null 2>&1; then
        export DEBIAN_FRONTEND=noninteractive
        again sh -c 'apt-get update && apt-get install -y --no-install-recommends xwayland xfce4 xfce4-terminal \
            dbus-x11 x11-xkb-utils xkb-data fonts-dejavu-core adwaita-icon-theme'
    elif command -v pacman >/dev/null 2>&1; then
        again pacman -Sy --needed --noconfirm xorg-xwayland xfce4 dbus xorg-xkbcomp xkeyboard-config ttf-dejavu adwaita-icon-theme
    elif command -v dnf >/dev/null 2>&1; then
        again dnf install -y xorg-x11-server-Xwayland xfce4-session xfwm4 xfce4-panel xfdesktop xfce4-settings \
            xfce4-terminal Thunar dbus-x11 xkbcomp xkeyboard-config dejavu-sans-fonts adwaita-icon-theme
    elif command -v zypper >/dev/null 2>&1; then
        again zypper --non-interactive install xwayland xfce4-session xfwm4 xfce4-panel xfdesktop xfce4-settings \
            xfce4-terminal thunar dbus-1-x11 xkbcomp xkeyboard-config dejavu-fonts adwaita-icon-theme
    elif command -v xbps-install >/dev/null 2>&1; then
        again xbps-install -Sy xorg-server-xwayland xfce4 dbus-x11 xkbcomp xkeyboard-config dejavu-fonts-ttf adwaita-icon-theme
    elif command -v apk >/dev/null 2>&1; then
        again apk add xwayland xfce4 xfce4-terminal dbus-x11 xkbcomp xkeyboard-config font-dejavu adwaita-icon-theme
    else
        echo "desktop: no package manager this script knows" >&2
        exit 1
    fi
    ;;
start)
    W=${2:-1280}
    H=${3:-720}
    mkdir -p "$RUN" /tmp/.X11-unix
    chmod 700 "$RUN"
    chmod 1777 /tmp/.X11-unix
    # A desktop from before (the app was closed): its X server and session end first.
    for f in "$RUN/xwayland.pid" "$RUN/session.pid" "$RUN/bus.pid"; do
        [ -f "$f" ] && kill "$(cat "$f")" 2>/dev/null
        rm -f "$f"
    done
    rm -f /tmp/.X11-unix/X1 /tmp/.X1-lock
    XDG_RUNTIME_DIR=$RUN WAYLAND_DISPLAY=wayland-0 \
        Xwayland :1 -geometry "${W}x${H}" -shm -noreset -nolisten tcp >"$RUN/xwayland.log" 2>&1 &
    echo $! >"$RUN/xwayland.pid"
    i=0
    while [ ! -S /tmp/.X11-unix/X1 ] && [ $i -lt 100 ]; do
        sleep 0.1
        i=$((i + 1))
    done
    # XFCE's compositor off: there is no GPU, so it only costs CPU, and on some systems (Kali)
    # its overlay window stayed black over the whole desktop. Set in xfwm4's own settings file,
    # which XFCE writes on its first start.
    conf="${HOME:-/root}/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml"
    if [ -f "$conf" ] && grep -q 'name="use_compositing"' "$conf"; then
        sed -i 's|\(name="use_compositing" type="bool" value=\)"true"|\1"false"|' "$conf"
    elif [ -f "$conf" ] && grep -q '<property name="general" type="empty">' "$conf"; then
        sed -i 's|<property name="general" type="empty">|&\n    <property name="use_compositing" type="bool" value="false"/>|' "$conf"
    else
        mkdir -p "$(dirname "$conf")"
        cat >"$conf" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
  </property>
</channel>
XML
    fi
    echo $$ >"$RUN/session.pid"
    # GLYCIN_DISABLE_SANDBOX: GTK's image loader (glycin) without bubblewrap, which cannot
    # work here (no namespaces on Android); with it every icon failed and XFCE's panel died.
    export XDG_RUNTIME_DIR=$RUN DISPLAY=:1 GDK_BACKEND=x11 QT_QPA_PLATFORM=xcb \
        XDG_SESSION_TYPE=x11 XDG_CURRENT_DESKTOP=XFCE GLYCIN_DISABLE_SANDBOX=i-know-the-risks \
        SYSTEMD_IN_CHROOT=1
    unset WAYLAND_DISPLAY
    # No system-wide D-Bus here (no init system), so nothing can answer a password prompt;
    # the user is root and needs none. Policy-kit agents would only show an error at login.
    autostart="${HOME:-/root}/.config/autostart"
    mkdir -p "$autostart"
    for f in /etc/xdg/autostart/*polkit*.desktop; do
        [ -f "$f" ] && printf '[Desktop Entry]\nHidden=true\n' >"$autostart/${f##*/}"
    done
    # The session bus: started here, at a fixed address, rather than by each system's
    # launcher (dbus-launch hung on Arch, and its bus was gone before XFCE connected). Every
    # system with D-Bus has dbus-daemon. It ends with the session.
    rm -f "$RUN/bus"
    dbus-daemon --session --address="unix:path=$RUN/bus" --nofork --nopidfile >"$RUN/bus.log" 2>&1 &
    bus=$!
    echo $bus >"$RUN/bus.pid"
    trap 'kill $bus 2>/dev/null' EXIT INT TERM HUP
    i=0
    while [ ! -S "$RUN/bus" ] && [ $i -lt 50 ]; do
        sleep 0.1
        i=$((i + 1))
    done
    export DBUS_SESSION_BUS_ADDRESS="unix:path=$RUN/bus"
    startxfce4 >"$RUN/session.log" 2>&1
    ;;
*)
    echo "usage: desktop.sh install | start WIDTH HEIGHT" >&2
    exit 2
    ;;
esac
