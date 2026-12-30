import type { ReactNode } from "react";

import { Nav as DetailViewNav } from "metabase/detail-view/components";
import type { DetailViewState } from "metabase/redux/store";

type AppBarInfoProps = {
  detailView: DetailViewState | null;
  collectionBreadcrumbs?: ReactNode;
  questionLineage?: ReactNode;
  isQuestionLineageVisible?: boolean;
  isCollectionPathVisible?: boolean;
};

export function AppBarInfo({
  detailView,
  collectionBreadcrumbs,
  questionLineage,
  isQuestionLineageVisible,
  isCollectionPathVisible,
}: AppBarInfoProps) {
  if (detailView) {
    return <DetailViewNav detailView={detailView} />;
  }
  if (isQuestionLineageVisible) {
    return questionLineage;
  }
  return isCollectionPathVisible ? collectionBreadcrumbs : null;
}
