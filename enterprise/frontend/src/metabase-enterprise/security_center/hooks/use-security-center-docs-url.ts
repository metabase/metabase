import { useDocsUrl } from "metabase/common/hooks";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";

/**
 * A Metabase docs URL, and whether Security Center shows it. Admins always see docs links, since they follow the
 * docs to fix what the page reports. Other users follow the `show-metabase-links` setting.
 */
export const useSecurityCenterDocsUrl = (
  page: string,
  options?: { anchor?: string; latest?: boolean },
) => {
  const { url, showMetabaseLinks } = useDocsUrl(page, options);
  const isAdmin = useSelector(getUserIsAdmin);
  return { url, showMetabaseLinks: showMetabaseLinks || isAdmin };
};
