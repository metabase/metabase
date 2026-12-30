import { renderWithProviders, screen } from "__support__/ui";

import { AppBarInfo } from "./AppBarInfo";

type SetupOpts = {
  isQuestionLineageVisible?: boolean;
  isCollectionPathVisible?: boolean;
};

function setup({
  isQuestionLineageVisible = false,
  isCollectionPathVisible = false,
}: SetupOpts = {}) {
  renderWithProviders(
    <AppBarInfo
      detailView={null}
      collectionBreadcrumbs={<span>Collections</span>}
      questionLineage={<span>Question lineage</span>}
      isQuestionLineageVisible={isQuestionLineageVisible}
      isCollectionPathVisible={isCollectionPathVisible}
    />,
  );
}

describe("AppBarInfo", () => {
  it("renders question lineage before collection breadcrumbs", () => {
    setup({ isQuestionLineageVisible: true, isCollectionPathVisible: true });
    expect(screen.getByText("Question lineage")).toBeInTheDocument();
    expect(screen.queryByText("Collections")).not.toBeInTheDocument();
  });

  it("renders collection breadcrumbs when lineage is hidden", () => {
    setup({ isCollectionPathVisible: true });
    expect(screen.getByText("Collections")).toBeInTheDocument();
  });

  it("renders neither slot when both are hidden", () => {
    setup();
    expect(screen.queryByText("Question lineage")).not.toBeInTheDocument();
    expect(screen.queryByText("Collections")).not.toBeInTheDocument();
  });
});
