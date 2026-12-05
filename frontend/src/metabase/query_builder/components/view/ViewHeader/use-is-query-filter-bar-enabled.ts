import { getIsWebApp } from "metabase/embedding/selectors";
import { useSelector } from "metabase/redux";

// FIXME: Hack for Better Filters development. Remove before merging the integration branch.
const isOptedIn = () => {
  try {
    return window.localStorage.getItem("metabase-query-filter-bar") === "true";
  } catch {
    return false;
  }
};

export const useIsQueryFilterBarEnabled = () => {
  const isWebApp = useSelector(getIsWebApp);
  return isWebApp && isOptedIn();
};
