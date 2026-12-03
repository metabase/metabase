import userEvent from "@testing-library/user-event";

import {
  setupGetPythonLibraryEndpoint,
  setupUpdatePythonLibraryEndpoint,
} from "__support__/server-mocks";
import { act, renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";

import { PythonLibraryEditorPage } from "./PythonLibraryEditorPage";

function renderLibrary(path: string) {
  return renderWithProviders(
    <Route path="/">
      <Route path="library/:path" element={<PythonLibraryEditorPage />} />
      <Route path="elsewhere" element={<div>Other page</div>} />
    </Route>,
    {
      withRouter: true,
      initialRoute: `/library/${path}`,
      withUndos: true,
    },
  );
}

describe("PythonLibraryEditorPage", () => {
  it("shows the starter comments in the built-in empty library", async () => {
    const path = "common.py";
    setupGetPythonLibraryEndpoint({ path, source: "" });
    renderLibrary(path);

    expect(
      await screen.findByDisplayValue(/^# This is your Python library\./),
    ).toBeVisible();
  });

  it("keeps the user's draft available to retry after a failed save", async () => {
    const path = "common.py";
    setupGetPythonLibraryEndpoint({ path, source: "# Stored library" });
    const update = defer<Response>();
    const failureResponse = new Response(null, { status: 400 });
    setupUpdatePythonLibraryEndpoint(path, update.promise);

    try {
      const { router } = renderLibrary(path);
      const editor = await screen.findByRole("textbox");
      expect(editor).toHaveValue("# Stored library");
      await userEvent.clear(editor);
      await userEvent.type(editor, "# Unsaved edit");
      const save = screen.getByRole("button", { name: "Save" });
      await userEvent.click(save);
      expect(save).toBeDisabled();

      act(() => checkNotNull(router).navigate("/elsewhere"));
      const dialog = await screen.findByRole("dialog", {
        name: "Discard your changes?",
      });
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Cancel" }),
      );

      update.resolve(failureResponse);
      expect(
        await screen.findByText("Python library could not be saved"),
      ).toBeInTheDocument();
      expect(editor).toHaveValue("# Unsaved edit");
      expect(save).toBeEnabled();
    } finally {
      update.resolve(failureResponse);
    }
  });
});
