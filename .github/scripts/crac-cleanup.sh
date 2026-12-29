# shellcheck shell=bash
# How a script that makes a CRaC image ends. Source it.
# An image holds the memory of a process, secrets included, so it must not outlive the script that made it.

# Call FUNCTION when the script ends for any reason, also when it is cancelled. FUNCTION starts with `begin_cleanup`.
on_end() {
  # shellcheck disable=SC2064  # the name is known now
  trap "$1" EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
}

# From here on, neither an error nor a second signal may keep the image from being deleted.
begin_cleanup() {
  set +e
  trap - EXIT
  trap '' INT TERM
}

# kill_groups ID...: kill process groups. Restored copies have no command line to find them by.
kill_groups() {
  local group
  for group in "$@"; do kill -KILL -- "-$group" 2>/dev/null; done
}

# delete_image_directory DIRECTORY: fails, with an error, if something is left.
delete_image_directory() {
  # A killed JVM may still be writing.
  for _ in 1 2 3 4 5; do rm -rf "$1" && break; sleep 1; done
  [ -e "$1" ] || return 0
  echo "::error::The image was not deleted"
  return 1
}
