const tabSection = (testId: string) => ({
  tab: () => cy.findByTestId(testId),
  open: () => {
    cy.findByTestId(testId).click();
    cy.findByTestId(testId).should("have.attr", "aria-selected", "true");
  },
});

export const MainNavbar = {
  get: () => cy.findByTestId("main-navbar-root"),
  tabPanel: () => cy.findByTestId("main-navbar-tab-panel"),
  trash: () => cy.findByTestId("main-navbar-trash"),
  GettingStarted: {
    ...tabSection("main-navbar-getting-started-tab"),
    addDataButton: () => cy.findByTestId("main-navbar-add-your-data-button"),
    howToUseLink: () => cy.findByTestId("main-navbar-how-to-use-link"),
  },
  OfficialCollections: tabSection("main-navbar-official-collections-tab"),
  Collections: {
    ...tabSection("main-navbar-collections-tab"),
    newCollectionButton: () =>
      cy.findByTestId("main-navbar-new-collection-button"),
  },
  ExternalCollections: tabSection("main-navbar-external-collections-tab"),
  DataApps: tabSection("main-navbar-data-apps-tab"),
  Data: {
    ...tabSection("main-navbar-data-tab"),
    addDataButton: () => cy.findByTestId("main-navbar-add-data-button"),
    databasesLink: () => cy.findByTestId("main-navbar-databases-link"),
    modelsLink: () => cy.findByTestId("main-navbar-models-link"),
    metricsLink: () => cy.findByTestId("main-navbar-metrics-link"),
    library: () => cy.findByTestId("main-navbar-library"),
  },
  Bookmarks: {
    ...tabSection("main-navbar-bookmarks-tab"),
    list: () => cy.findByTestId("main-navbar-bookmark-list"),
  },
};
