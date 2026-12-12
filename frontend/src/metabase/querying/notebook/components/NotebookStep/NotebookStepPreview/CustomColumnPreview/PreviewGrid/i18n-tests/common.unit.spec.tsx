import { setupTranslateContentStringSpy } from "__support__/content-translation";
import { screen } from "__support__/ui";

import { setup } from "./setup.spec";

describe("PreviewGrid (OSS)", () => {
  const getContentTranslatorSpy = setupTranslateContentStringSpy();

  it("shows the untranslated column titles and values", async () => {
    setup();

    expect(await screen.findByText("Category")).toBeInTheDocument();
    expect(screen.getByText("Label")).toBeInTheDocument();
    expect(screen.getByText("Gizmo")).toBeInTheDocument();
    expect(screen.getByText("Gizmo label")).toBeInTheDocument();
    expect(getContentTranslatorSpy()).not.toHaveBeenCalled();
  });
});
