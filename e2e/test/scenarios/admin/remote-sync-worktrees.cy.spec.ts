const { H } = cy;

const BRANCH = "feature-branch";
const QUESTION_NAME = "Remote Sync Test Question";
const RENAMED_QUESTION_NAME = "Renamed In Worktree";

const grepBranch = (branch: string, text: string) =>
  cy.exec(`git -C ${H.LOCAL_GIT_PATH} grep -l '${text}' ${branch}`, {
    failOnNonZeroExit: false,
  });

const openSyncedQuestion = (name: string) => {
  cy.visit("/");
  H.goToSyncedCollection();
  H.collectionTable().findByText(name).click();
  cy.findByTestId("saved-question-header-title").should("have.value", name);
};

describe("Remote Sync worktrees", () => {
  beforeEach(() => {
    H.restore();
    cy.signInAsAdmin();
    H.activateToken("pro-self-hosted");
    H.setupGitSync();
    H.interceptTask();
    H.copySyncedCollectionFixture();
    H.commitToRepo();
    H.configureGitAndPullChanges("read-write");
  });

  it("pushes change made in worktree to its branch only", () => {
    cy.intercept("POST", "/api/ee/remote-sync/create-branch").as(
      "createFeatureBranch",
    );
    cy.intercept("POST", "/api/ee/remote-sync/worktree").as(
      "createFeatureWorktree",
    );
    cy.intercept("PUT", "/api/card/*").as("renameQuestion");

    H.DataStudio.visit();
    H.DataStudio.Worktrees.navItem().click();
    H.DataStudio.Worktrees.createWorktreeButton().click();
    H.DataStudio.Worktrees.branchInput().type(BRANCH);
    H.DataStudio.Worktrees.newBranchOption(BRANCH).click();
    H.DataStudio.Worktrees.submitCreateButton().click();
    cy.wait(["@createFeatureBranch", "@createFeatureWorktree"]);
    H.undoToast().should("contain.text", "Pulled the latest changes");
    H.DataStudio.Worktrees.worktreeRow(BRANCH).should(
      "contain.text",
      "Your checkout",
    );
    H.DataStudio.Worktrees.mainBranchCheckoutButton().should("be.visible");

    openSyncedQuestion(QUESTION_NAME);
    H.getGitSyncControls().should("contain.text", BRANCH);
    cy.findByTestId("saved-question-header-title")
      .clear()
      .type(RENAMED_QUESTION_NAME)
      .blur();
    cy.wait("@renameQuestion");

    H.pushChanges("Rename question in worktree");
    H.waitForTask({ taskName: "export" });
    H.undoToast().should("contain.text", "Pushed your changes");
    grepBranch(BRANCH, RENAMED_QUESTION_NAME).its("exitCode").should("eq", 0);
    grepBranch("main", RENAMED_QUESTION_NAME).its("exitCode").should("eq", 1);

    H.DataStudio.Worktrees.visit();
    H.DataStudio.Worktrees.mainBranchCheckoutButton().click();
    H.DataStudio.Worktrees.mainBranchCheckoutButton().should("not.exist");
    H.DataStudio.Worktrees.worktreeRow(BRANCH).should(
      "not.contain.text",
      "Your checkout",
    );

    cy.visit("/");
    H.goToSyncedCollection();
    H.getGitSyncControls().should("contain.text", "main");
    H.collectionTable().within(() => {
      cy.findByText(QUESTION_NAME).should("be.visible");
      cy.findByText(RENAMED_QUESTION_NAME).should("not.exist");
    });
  });
});
