import { screen } from "__support__/ui";

import type { SetupOpts } from "./setup";
import { setup as baseSetup } from "./setup";

function setup(opts: SetupOpts) {
  baseSetup({ ...opts });
}

describe("ImpossibleToCreateModelModal (EE without token)", () => {
  it("should show a help link when `show-metabase-links: true`", () => {
    setup({ showMetabaseLinks: true });

    const sqlSnippetLink = screen.getByRole("link", { name: "SQL snippets" });
    expect(sqlSnippetLink).toBeInTheDocument();
    expect(sqlSnippetLink).toHaveProperty(
      "href",
      "https://www.metabase.com/docs/latest/questions/native-editor/snippets?utm_source=product&utm_medium=docs&utm_campaign=models&utm_content=impossible_model_modal-snippets&source_plan=oss",
    );

    const referenceLink = screen.getByRole("link", {
      name: "reference the results of another saved question",
    });
    expect(referenceLink).toBeInTheDocument();
    expect(referenceLink).toHaveProperty(
      "href",
      "https://www.metabase.com/docs/latest/questions/native-editor/referencing-saved-questions-in-queries?utm_source=product&utm_medium=docs&utm_campaign=models&utm_content=impossible_model_modal-referencing_questions&source_plan=oss#referencing-models-and-saved-questions",
    );
  });

  it("should show a help link when `show-metabase-links: false`", () => {
    setup({ showMetabaseLinks: false });

    const sqlSnippetLink = screen.getByRole("link", { name: "SQL snippets" });
    expect(sqlSnippetLink).toBeInTheDocument();
    expect(sqlSnippetLink).toHaveProperty(
      "href",
      "https://www.metabase.com/docs/latest/questions/native-editor/snippets?utm_source=product&utm_medium=docs&utm_campaign=models&utm_content=impossible_model_modal-snippets&source_plan=oss",
    );

    const referenceLink = screen.getByRole("link", {
      name: "reference the results of another saved question",
    });
    expect(referenceLink).toBeInTheDocument();
    expect(referenceLink).toHaveProperty(
      "href",
      "https://www.metabase.com/docs/latest/questions/native-editor/referencing-saved-questions-in-queries?utm_source=product&utm_medium=docs&utm_campaign=models&utm_content=impossible_model_modal-referencing_questions&source_plan=oss#referencing-models-and-saved-questions",
    );
  });
});
