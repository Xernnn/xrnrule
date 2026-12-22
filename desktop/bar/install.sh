#!/bin/sh
# Installs the xrnrule bar widget and the `xrnrule` command (front / focus).
#
#     desktop/bar/install.sh
#
#   ~/.config/omarchy/plugins/<user>.xrnrule
#   ~/.local/bin/xrnrule
#
# Neither restarts the shell nor puts the widget on the bar, and it does not bind a key: the free
# Super+Alt letter is printed so you can bind `xrnrule focus` yourself.
set -eu

die() { echo "install.sh: $1" >&2; exit 1; }

here=$(cd -- "$(dirname -- "$0")" && pwd)
config=${XDG_CONFIG_HOME:-$HOME/.config}
[ -d "$config/omarchy" ] || die "no Omarchy here"
user=$(id -un | tr 'A-Z' 'a-z' | tr -cd 'a-z0-9_-')
[ -n "$user" ] || die "no user name"
plugin=$config/omarchy/plugins/$user.xrnrule
bin=${XDG_BIN_HOME:-$HOME/.local/bin}
mkdir -p "$bin"

# Made whole beside its place, then swapped in.
new=$config/omarchy/.$user.xrnrule.new
old=$config/omarchy/.$user.xrnrule.old
first=1
rm -rf "$new" "$old"
mkdir -p "$new" "$config/omarchy/plugins"
for file in "$here"/omarchy-plugin/*; do
  sed "s/@USER@/$user/g" "$file" > "$new/$(basename -- "$file")"
done
if [ -d "$plugin" ]; then first=; mv "$plugin" "$old"; fi
mv "$new" "$plugin"
rm -rf "$old"

install -m 755 "$here/xrnrule.mjs" "$bin/xrnrule"

echo "Installed. Next:"
if [ -n "$first" ]; then
  echo "  omarchy-shell shell rescanPlugins"
  echo "  the corner clock over laptop apps: add { \"id\": \"$user.xrnrule\" } to \"plugins\" in $config/omarchy/shell.json"
  echo "  and, if you want it, the bar widget: omarchy bar put $user.xrnrule --section right"
  echo "  omarchy restart shell"
else
  echo "  omarchy restart shell"
fi
echo "Bind a free Super+Alt letter to: $bin/xrnrule focus"
echo "(do not edit Hyprland from here; pick a free key with: hyprctl binds -j)"
