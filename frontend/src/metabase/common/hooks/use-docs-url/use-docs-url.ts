import { useSelector } from "metabase/redux";
import {
  type UtmProps,
  getDocsUrl,
  getLearnUrl,
} from "metabase/selectors/settings";
import { getShowMetabaseLinks } from "metabase/selectors/whitelabel";

type DocsUtmProps = Omit<UtmProps, "utm_medium"> & {
  utm_medium?: UtmProps["utm_medium"];
};

export const useDocsUrl = (
  page: string,
  {
    anchor,
    latest,
    utm,
  }: {
    anchor?: string;
    latest?: boolean;
    utm?: DocsUtmProps;
  } = {},
) => {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);
  const url = useSelector((state) =>
    getDocsUrl(state, {
      page,
      anchor,
      latest,
      utm: utm && {
        ...utm,
        utm_medium: utm.utm_medium ?? "docs",
      },
    }),
  );

  return { url, showMetabaseLinks };
};

export const useLearnUrl = (page: string) => {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);
  const url = getLearnUrl(page);

  return { url, showMetabaseLinks };
};
