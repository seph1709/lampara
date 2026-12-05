#!/bin/sh
# Lampara: the system's first user, as a desktop Linux installer (or WSL) makes it.
#
#   user-setup.sh "<system name>"
#
# Run by the app, as root, in the terminal the first time a system opens. It asks for a
# username and a password first (nothing to wait for), creates the user, then installs the
# real sudo with its progress shown, gives the user administrator rights and records the user
# in /etc/lampara/user. When this script exits, the app starts the terminal's shell again, as
# that user, and so does every later terminal (the app reads /etc/lampara/user and starts the
# shell with the user's ids). An empty name keeps root, also recorded, so the question is not
# asked again.
#
# Exit status: 0 done; 3 sudo could not be installed (the user is kept in
# /etc/lampara/user.pending, and only sudo is tried again next time); anything else: stopped
# (asked again next time).
name_of_system="${1:-Linux}"
conf=/etc/lampara/user
pending=/etc/lampara/user.pending
mkdir -p /etc/lampara

bold() { printf '\033[1m%s\033[0m\n' "$*"; }
dim() { printf '\033[2m%s\033[0m\n' "$*"; }
have() { command -v "$1" >/dev/null 2>&1; }
has_sudo() { [ -x /usr/bin/sudo ] || [ -x /bin/sudo ]; }
# Chimera has no sudo: its administrator tool is doas (opendoas), which Lampara's sudo calls.
has_admin() { has_sudo || [ -x /usr/bin/doas ]; }

bold "Setting up $name_of_system"
echo

# 1. The user: asked first, so the questions never wait on a download.
name=""
if [ -f "$pending" ]; then
    name="$(cat "$pending")"
    grep -q "^$name:" /etc/passwd || name=""
    [ -n "$name" ] && echo "Finishing the setup of $name: sudo was not installed last time."
fi
if [ -z "$name" ]; then
    echo "Create a user for $name_of_system. It does not need to match any other account."
    echo "Administrator commands then run with sudo, which asks for this user's password."
    echo "(Leave the name empty to keep using root.)"
    echo
    while :; do
        printf 'New username: '
        IFS= read -r name || exit 1
        if [ -z "$name" ]; then
            echo root > "$conf"
            exit 0   # root: Lampara's built-in sudo covers it, nothing to download
        fi
        if [ "$name" = root ]; then
            echo "root already exists: choose another name, or leave it empty to keep root."
            continue
        fi
        if printf '%s' "$name" | grep -Eq '^[a-z_][a-z0-9_-]{0,31}$'; then break; fi
        echo "Use lowercase letters, digits, - and _, starting with a letter (at most 32)."
    done

    shell=/bin/sh
    [ -x /bin/bash ] && shell=/bin/bash
    # Systems without useradd (Chimera's bootstrap image): shadow brings it, and passwd.
    if ! have useradd && ! have adduser && have apk; then
        echo
        bold "Installing the user tools (shadow)"
        apk add shadow </dev/null || exit 1   # no keyboard: Chimera's apk would ask [Y/n]
    fi
    # The password check of Fedora's images wants a dictionary they do not ship
    # ("BAD PASSWORD: ... error loading dictionary"): without it, that check is off.
    if [ -f /etc/security/pwquality.conf ] && ! ls /usr/share/cracklib/pw_dict* >/dev/null 2>&1 \
        && ! grep -q '^dictcheck' /etc/security/pwquality.conf; then
        printf '\n# Lampara: this image has no cracklib dictionary to check against.\ndictcheck = 0\n' >> /etc/security/pwquality.conf
    fi
    if ! grep -q "^$name:" /etc/passwd; then
        if have useradd; then
            useradd -m -s "$shell" "$name" || exit 1
        elif have adduser; then
            adduser -D -s "$shell" "$name" || exit 1   # busybox (Alpine)
        else
            echo "Cannot create users here: neither useradd nor adduser is installed." >&2
            exit 1
        fi
    fi
    # The home is the user's (Lampara's runtime records owners: ls -l, git and ssh see them).
    home_dir="$(grep "^$name:" /etc/passwd | cut -d: -f6)"
    [ -n "$home_dir" ] && chown -R "$name:$(id -g "$name" 2>/dev/null || echo "$name")" "$home_dir" 2>/dev/null
    echo
    echo "Choose a password for $name (sudo asks for it). It is not shown as you type."
    tries=0
    until passwd "$name"; do
        tries=$((tries + 1))
        if [ "$tries" -ge 5 ]; then
            echo "No password set. Set one later with: sudo passwd $name" >&2
            break
        fi
        echo "Try again."
    done
    echo "$name" > "$pending"
fi

# 2. The real sudo, the smallest download that brings it, with its progress shown.
apt_main_only() {
    # Only the "main" section of each source the system lists: sudo is there, and its package
    # list is a fraction of the whole (Ubuntu: 34 MB of 202 MB). Fetched into a folder of its
    # own and removed after, so the system's own lists stay as they were.
    lists=/var/lib/lampara/apt-lists
    src=/var/lib/lampara/sudo.list
    mkdir -p "$lists/partial"
    : > "$src"
    for f in /etc/apt/sources.list /etc/apt/sources.list.d/*.list; do
        [ -f "$f" ] || continue
        awk '$1 == "deb" {
            n = 2; opts = "";
            if ($2 ~ /^\[/) { opts = $2; n = 3; while (opts !~ /\]$/ && n <= NF) { opts = opts " " $n; n++ } }
            for (i = n + 2; i <= NF; i++) if ($i == "main") { print "deb " (opts == "" ? "" : opts " ") $n " " $(n + 1) " main"; break }
        }' "$f" >> "$src"
    done
    for f in /etc/apt/sources.list.d/*.sources; do
        [ -f "$f" ] || continue
        # deb822 stanzas: one line per suite, main only, keeping the signing key.
        awk 'function flush() {
                if (types ~ /(^| )deb( |$)/ && comps ~ /(^| )main( |$)/ && enabled != "no") {
                    ns = split(suites, s, " "); nu = split(uris, u, " ");
                    for (i = 1; i <= nu; i++) for (j = 1; j <= ns; j++)
                        print "deb " (key == "" ? "" : "[signed-by=" key "] ") u[i] " " s[j] " main";
                }
                types = uris = suites = comps = key = enabled = "";
             }
             /^[ \t]*$/ { flush(); next }
             { k = tolower($1); sub(/:$/, "", k); v = $0; sub(/^[^:]*:[ \t]*/, "", v) }
             k == "types" { types = v } k == "uris" { uris = v } k == "suites" { suites = v }
             k == "components" { comps = v } k == "signed-by" { key = v } k == "enabled" { enabled = tolower(v) }
             END { flush() }' "$f" >> "$src"
    done
    opts="-o Dir::State::Lists=$lists"
    if [ -s "$src" ]; then
        opts="$opts -o Dir::Etc::SourceList=$src -o Dir::Etc::SourceParts=-"
    fi
    # shellcheck disable=SC2086 # the options are words
    apt-get $opts update && apt-get $opts install -y --no-install-recommends sudo
    rc=$?
    rm -rf "$lists" "$src"
    return $rc
}

if ! has_admin; then
    echo
    bold "Installing sudo"
    if have apt-get; then
        export DEBIAN_FRONTEND=noninteractive
        apt_main_only
    elif have apk; then
        apk add sudo </dev/null 2>/dev/null || apk add opendoas </dev/null   # Chimera: doas
    elif have dnf; then
        # One repository rather than all of them: BaseOS (Rocky), else Fedora's own.
        dnf install -y --setopt=install_weak_deps=False --disablerepo='*' --enablerepo=baseos sudo 2>/dev/null \
            || dnf install -y --setopt=install_weak_deps=False --disablerepo='*' --enablerepo=fedora sudo 2>/dev/null \
            || dnf install -y --setopt=install_weak_deps=False sudo
    elif have pacman; then
        pacman -Sy --noconfirm --needed sudo
    elif have zypper; then
        zypper --non-interactive install --no-recommends sudo
    elif have xbps-install; then
        xbps-install -Sy sudo
    fi
    if ! has_admin; then
        echo
        echo "sudo could not be installed now (is the phone online?). You stay root for now;"
        echo "Lampara finishes this the next time $name_of_system opens."
        exit 3
    fi
fi

# A sudo or doas that lost its set-user-ID bit (some images strip it) cannot raise anyone.
for f in /usr/bin/sudo /bin/sudo /usr/bin/doas; do
    [ -f "$f" ] && [ ! -u "$f" ] && chmod u+s "$f"
done

# 3. Administrator rights, by the user's name so they hold whatever the groups are, and the
# administrators' group of each family where it exists: sudo (Debian, Ubuntu), wheel (the rest).
# A `sudo` group everywhere (Alpine, Fedora, Arch and Void have only wheel): Debian-style
# commands and checks (usermod -aG sudo NAME, "is NAME in the sudo group") work as written.
if ! grep -q '^sudo:' /etc/group; then
    if have groupadd; then groupadd -r sudo; elif have addgroup; then addgroup -S sudo; fi 2>/dev/null
fi
for g in sudo wheel; do
    if grep -q "^$g:" /etc/group; then
        if have usermod; then usermod -aG "$g" "$name"; elif have addgroup; then addgroup "$name" "$g"; fi
    fi
done 2>/dev/null
mkdir -p /etc/sudoers.d
# !targetpw: openSUSE's sudo asks for root's password by default (targetpw); this user's
# own password is the one they know.
printf '# Lampara: the user made when %s was set up.\nDefaults:%s !targetpw\n%s ALL=(ALL:ALL) ALL\n' "$name_of_system" "$name" "$name" > /etc/sudoers.d/lampara-user
# Members of the sudo group are administrators, as on Debian and Ubuntu (where /etc/sudoers
# says so already).
if ! grep -Eq '^%sudo[[:space:]]' /etc/sudoers 2>/dev/null; then
    printf '%%sudo ALL=(ALL:ALL) ALL\n' >> /etc/sudoers.d/lampara-user
fi
chmod 0440 /etc/sudoers.d/lampara-user
if [ -f /etc/sudoers ] && ! grep -Eq '^[@#]includedir[[:space:]]+/etc/sudoers.d' /etc/sudoers; then
    printf '\n@includedir /etc/sudoers.d\n' >> /etc/sudoers
fi
# doas (Chimera): the same right. Without "persist": doas checks its timestamp file's group
# against the user's, which the runtime shows as root's ("timestamp uid, gid or mode wrong"),
# so the password is asked each time.
if [ -x /usr/bin/doas ] && ! has_sudo; then
    printf '# Lampara: the user made when %s was set up.\npermit %s\n' "$name_of_system" "$name" > /etc/doas.conf
    chmod 0600 /etc/doas.conf
fi

# chpasswd and newusers (echo "user:password" | chpasswd, in many guides): Void's and
# Chimera's PAM rules for them end in pam_permit, which accepts the new password and stores
# nothing. An /etc/pam.d rule (read before the system's own) stores it, as Debian's and
# Fedora's do.
for svc in chpasswd newusers; do
    for f in "/etc/pam.d/$svc" "/usr/lib/pam.d/$svc"; do
        [ -f "$f" ] || continue
        if grep -Eq '^password[[:space:]]+required[[:space:]]+pam_permit\.so' "$f"; then
            mkdir -p /etc/pam.d
            sed -E 's/^password([[:space:]]+)required([[:space:]]+)pam_permit\.so.*/# Lampara: store the password (pam_permit stored nothing)\npassword\1required\2pam_unix.so sha512 shadow/' "$f" > "/etc/pam.d/$svc.lampara" \
                && mv "/etc/pam.d/$svc.lampara" "/etc/pam.d/$svc"
        fi
        break
    done
done

echo "$name" > "$conf"
rm -f "$pending"
if have apt-get && [ -z "$(ls /var/lib/apt/lists 2>/dev/null | grep -v -e '^lock$' -e '^partial$' -e '^auxfiles$')" ]; then
    echo
    dim "Before installing other packages, fetch the package list once: sudo apt update"
fi
exit 0
