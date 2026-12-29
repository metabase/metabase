import { useHasTokenFeature } from "metabase/common/hooks";
import { PLUGIN_IS_EE_BUILD } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { getDocsUrl } from "metabase/selectors/settings";
import { getPlan, getSetting, useSetting } from "metabase/settings";
import type { EmbeddingHomepageDismissReason } from "metabase-types/api";

import { EmbedHomepageView } from "./EmbedHomepageView";
import { dismissEmbeddingHomepage } from "./actions";

const DOCS_UTM = {
  utm_campaign: "embedding",
  utm_content: "embedding-homepage",
};

export const EmbedHomepage = () => {
  const dispatch = useDispatch();
  const exampleDashboardId = useSetting("example-dashboard-id");
  const hasEmbeddingFeature = useHasTokenFeature("embedding");

  const embeddingDocsUrl = useSelector((state) =>
    // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- only visible to admins
    getDocsUrl(state, { page: "embedding/start", utm: DOCS_UTM }),
  );

  const learnMoreInteractiveEmbedding = useSelector((state) =>
    // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- this is only visible to admins
    getDocsUrl(state, { page: "embedding/full-app-embedding", utm: DOCS_UTM }),
  );

  const learnMoreStaticEmbedding = useSelector((state) =>
    // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- this is only visible to admins
    getDocsUrl(state, { page: "embedding/guest-embedding", utm: DOCS_UTM }),
  );

  const embedJsDocsUrl = useSelector((state) =>
    // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- this is only visible to admins
    getDocsUrl(state, { page: "embedding/modular-embedding", utm: DOCS_UTM }),
  );

  const analyticsDocsUrl = useSelector((state) =>
    // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- only visible to admins
    getDocsUrl(state, {
      page: "embedding/introduction",
      latest: true,
      utm: DOCS_UTM,
    }),
  );

  const plan = useSelector((state) =>
    getPlan(getSetting(state, "token-features")),
  );

  const utmTags = `?utm_source=product&source_plan=${plan}&utm_content=embedding-homepage`;

  const onDismiss = (reason: EmbeddingHomepageDismissReason) => {
    dispatch(dismissEmbeddingHomepage(reason));
  };

  const variant = PLUGIN_IS_EE_BUILD.isEEBuild() ? "ee" : "oss";

  return (
    <EmbedHomepageView
      onDismiss={onDismiss}
      exampleDashboardId={exampleDashboardId}
      embedJsDocsUrl={embedJsDocsUrl}
      variant={variant}
      hasEmbeddingFeature={hasEmbeddingFeature}
      embeddingDocsUrl={embeddingDocsUrl}
      analyticsDocsUrl={analyticsDocsUrl}
      learnMoreInteractiveEmbedUrl={learnMoreInteractiveEmbedding}
      learnMoreStaticEmbedUrl={learnMoreStaticEmbedding}
      sdkQuickstartUrl={"https://metaba.se/sdk-quick-start" + utmTags}
      sdkDocsUrl={"https://metaba.se/sdk-docs" + utmTags}
    />
  );
};
