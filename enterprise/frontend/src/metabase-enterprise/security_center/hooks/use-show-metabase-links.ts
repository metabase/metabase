import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { getShowMetabaseLinks } from "metabase/selectors/whitelabel";

/**
 * Whether Security Center shows links to the Metabase docs. Admins always see them, since they follow the docs
 * to fix what the page reports. Other users follow the `show-metabase-links` setting.
 */
export const useShowMetabaseLinks = () => {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);
  const isAdmin = useSelector(getUserIsAdmin);
  return showMetabaseLinks || isAdmin;
};
