/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { t } from "ttag";

import libraryUpsellImage from "assets/img/data-studio-library-upsell.svg";

import { BaseUpsellPage } from "../../components/BaseUpsellPage";

export function LibraryUpsellPage() {
  return (
    <BaseUpsellPage
      campaign="data-studio-library"
      location="data-studio-library-page"
      feature="library"
      header={t`Semantic layer`}
      title={t`Bring more order to your analytics`}
      description={t`Create a shared semantic layer of datasets and metrics your team can rely on, so things stay consistent as your data and downstream content grows.`}
      image={libraryUpsellImage}
      variant="image-full-height"
    />
  );
}
