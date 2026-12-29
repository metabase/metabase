import { useSelector } from "metabase/redux";
import {
  type UtmProps,
  getDocsUrl,
  getLearnUrl,
} from "metabase/selectors/settings";
import { getShowMetabaseLinks } from "metabase/selectors/whitelabel";

/**
 * A docs link tagged with UTM parameters, and whether Metabase links may be shown.
 * `utm_source` defaults to `product` and `utm_medium` to `docs`.
 */
export const useDocsUrl = (
  page: string,
  {
    anchor,
    latest,
    utm,
  }: {
    anchor?: string;
    latest?: boolean;
    utm?: UtmProps;
  } = {},
) => {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);
  const url = useSelector((state) =>
    getDocsUrl(state, { page, anchor, latest, utm }),
  );

  return { url, showMetabaseLinks };
};

/**
 * A Learn link tagged with UTM parameters, and whether Metabase links may be shown.
 * `utm_source` defaults to `product` and `utm_medium` to `learn`.
 */
export const useLearnUrl = (page: string, { utm }: { utm?: UtmProps } = {}) => {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);
  const url = getLearnUrl({ page, utm });

  return { url, showMetabaseLinks };
};
