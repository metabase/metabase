import { render, screen } from "__support__/ui";

import { UnsupportedReactVersionError } from "./UnsupportedReactVersionError";

// React 19.1.1 because the SDK requires React 19.2 (see host-react-version.ts).
// When the minimum moves up, fake a version below it and update the message.
jest.mock("react", () => ({
  ...jest.requireActual("react"),
  version: "19.1.1",
}));

const UNSUPPORTED_REACT_MESSAGE =
  "The Metabase modular embedding SDK requires React 19.2 or later, but this application is running React 19.1.1. Upgrade your application to React 19.2 or later to display embedded content.";

describe("UnsupportedReactVersionError", () => {
  it("shows the unsupported React message and logs it to the console", () => {
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => {});

    render(<UnsupportedReactVersionError />);

    expect(screen.getByRole("alert")).toHaveTextContent(
      UNSUPPORTED_REACT_MESSAGE,
    );
    expect(consoleError).toHaveBeenCalledWith(UNSUPPORTED_REACT_MESSAGE);

    consoleError.mockRestore();
  });
});
