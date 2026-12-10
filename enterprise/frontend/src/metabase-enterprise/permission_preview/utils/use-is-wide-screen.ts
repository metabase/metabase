import { useMedia } from "react-use";

const WIDE_SCREEN_QUERY = "(min-width: 80rem)";

/** Whether the screen is wide enough for Explain access to sit beside the preview */
export function useIsWideScreen() {
  return useMedia(WIDE_SCREEN_QUERY);
}
