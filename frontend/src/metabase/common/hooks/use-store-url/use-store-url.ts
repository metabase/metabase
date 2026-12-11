import { useSelector } from "metabase/redux";
import {
  type StorePaths,
  type UrlModifier,
  getStoreUrl,
} from "metabase/selectors/settings";

export function useStoreUrl(
  storePath: StorePaths = "",
  ...modifiers: UrlModifier[]
) {
  return useSelector((state) =>
    modifiers.reduce(
      (url, modify) => modify(state, url),
      getStoreUrl(state, storePath),
    ),
  );
}
