# Starts lace-host in Termux and installs it first if needed. Bash reads this
# from stdin, so everything is in a function and children get another stdin.
lace_main() {
  set -eu
  local port=@PORT@ secret=@SECRET@ token=@TOKEN@
  local version=@VERSION@ sha256=@SHA256@
  local dir="$HOME/.local/share/lace-code/bin/$version"
  local bin="$dir/lace-host"

  matches() {
    [ -x "$1" ] && [ "$(sha256sum <"$1")" = "$sha256  -" ]
  }

  # A subshell, so the host and its terminals keep the user's umask.
  install_host() (
    umask 077
    mkdir -p "$dir" || exit 22
    temp="$dir/.download.$$"
    trap 'rm -f "$temp"' EXIT
    : >"$temp" || exit 22
    exec 3<>"/dev/tcp/127.0.0.1/$port" || exit 20
    printf 'BOOT %s\n' "$token" >&3 || exit 20
    error=$(LC_ALL=C cat <&3 2>&1 >"$temp") || case $error in
      *space* | *quota*) exit 22 ;;
      *) exit 21 ;;
    esac
    exec 3>&-
    chmod 700 "$temp" || exit 22
    matches "$temp" || exit 21
    mv -f "$temp" "$bin" || exit 22
  )

  if ! matches "$bin"; then
    local code=0
    install_host </dev/null || code=$?
    case $code in
      0) ;;
      20) echo "lace: cannot reach the app" >&2 ;;
      21) echo "lace: the download did not arrive intact" >&2 ;;
      *) echo "lace: cannot write to $dir" >&2 ;;
    esac
    [ "$code" = 0 ] || exit "$code"
  fi
  exec "$bin" connect <<<"$port $secret"
}
lace_main
