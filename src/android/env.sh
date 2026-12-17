# Source from the repository root: source src/android/env.sh
# Keep downloaded tools outside /tmp and outside the Git checkout.
phone_relay_toolchains="${PHONE_RELAY_TOOLCHAINS:-${XDG_DATA_HOME:-$HOME/.local/share}/phone-relay/toolchains}"

if [[ ! -x "$phone_relay_toolchains/jdk21/bin/javac" || ! -d "$phone_relay_toolchains/android-sdk" ]]; then
  printf 'Phone Relay toolchain is incomplete at %s. See "Android tools" in README.md.\n' "$phone_relay_toolchains" >&2
  unset phone_relay_toolchains
  return 1
fi

export JAVA_HOME="$phone_relay_toolchains/jdk21"
export ANDROID_HOME="$phone_relay_toolchains/android-sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
unset phone_relay_toolchains
