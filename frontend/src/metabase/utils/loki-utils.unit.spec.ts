import { fireEvent, within } from "__support__/ui";

import { openImageBlobOnStorybook } from "./loki-utils";

const createObjectURL = jest.fn<string, [Blob]>();
const revokeObjectURL = jest.fn<void, [string]>();
let root: HTMLDivElement;
let originalHeight: string;
const createDescriptor = Object.getOwnPropertyDescriptor(
  URL,
  "createObjectURL",
);
const revokeDescriptor = Object.getOwnPropertyDescriptor(
  URL,
  "revokeObjectURL",
);

beforeEach(() => {
  createObjectURL.mockReset().mockReturnValue("blob:export");
  revokeObjectURL.mockReset();
  Object.defineProperty(URL, "createObjectURL", {
    configurable: true,
    value: createObjectURL,
  });
  Object.defineProperty(URL, "revokeObjectURL", {
    configurable: true,
    value: revokeObjectURL,
  });
  originalHeight = document.body.style.height;
  root = document.createElement("div");
  root.id = "storybook-root";
  document.body.append(root);
});

afterEach(() => {
  root.remove();
  document.body.style.height = originalHeight;
  if (createDescriptor) {
    Object.defineProperty(URL, "createObjectURL", createDescriptor);
  } else {
    Reflect.deleteProperty(URL, "createObjectURL");
  }
  if (revokeDescriptor) {
    Object.defineProperty(URL, "revokeObjectURL", revokeDescriptor);
  } else {
    Reflect.deleteProperty(URL, "revokeObjectURL");
  }
});

it.each([
  { event: "load", expectedMarkers: 1 },
  { event: "error", expectedMarkers: 0 },
] as const)(
  "releases the export URL on $event",
  ({ event, expectedMarkers }) => {
    const canvas = document.createElement("canvas");
    openImageBlobOnStorybook({ canvas, blob: new Blob() });

    expect(revokeObjectURL).not.toHaveBeenCalled();
    expect(
      within(root).queryByTestId("image-downloaded"),
    ).not.toBeInTheDocument();

    fireEvent[event](within(root).getByRole("img"));

    expect(revokeObjectURL).toHaveBeenCalledTimes(1);
    expect(revokeObjectURL).toHaveBeenCalledWith("blob:export");
    expect(within(root).queryAllByTestId("image-downloaded")).toHaveLength(
      expectedMarkers,
    );
  },
);
