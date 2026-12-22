import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { fireEvent, renderWithProviders, screen } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { createMockCollection } from "metabase-types/api/mocks";

import { CSVUpload } from "./CSVUpload";

const CSV_FILE = new File(["test,data"], "bank-statement.csv", {
  type: "text/csv",
});
const TSV_FILE = new File(["test,data"], "pokemon-cards.tsv", {
  type: "text/tab-separated-values",
});
const MP3_FILE = new File(["test,data"], "intro.mp3", { type: "audio/mpeg" });
const LARGE_FILE = new File(["test,data"], "large-dataset.csv", {
  type: "text/csv",
});
Object.defineProperty(LARGE_FILE, "size", { value: 200 * 1024 * 1024 + 1 });

const TOO_LARGE_ERROR = "Sorry, this file is too large";
const MULTIPLE_FILES_ERROR = "Please upload files individually";
const FILE_TYPE_ERROR = "Sorry, this file type is not supported";

function setup() {
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ ...ROOT_COLLECTION, can_write: true }),
    ],
  });
  const onClose = jest.fn();
  renderWithProviders(<CSVUpload onClose={onClose} />);
  return { onClose };
}

describe("CSVUpload", () => {
  it("asks for a file and keeps the upload disabled until there is one", () => {
    setup();

    expect(screen.getByText("Drag and drop a file here")).toBeInTheDocument();
    expect(
      screen.getByText(".csv or .tsv files, 50 MB max"),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Select a file" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Upload" })).toBeDisabled();
  });

  it("uploads the file and closes the modal", async () => {
    fetchMock.post("path:/api/upload/csv", "3", { delay: 1000 });
    const { onClose } = setup();
    await selectFile(CSV_FILE);

    await userEvent.click(screen.getByRole("button", { name: "Upload" }));

    expect(onClose).toHaveBeenCalledTimes(1);
    expect(fetchMock.callHistory.calls("path:/api/upload/csv")).toHaveLength(1);
  });

  it("removes the selected file", async () => {
    setup();
    await selectFile(CSV_FILE);

    await userEvent.click(screen.getByRole("button", { name: "Remove" }));

    expect(screen.getByText("Drag and drop a file here")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Upload" })).toBeDisabled();
  });

  describe("file input", () => {
    it("accepts a file, the same file again, and then another file", async () => {
      setup();

      await selectFile(CSV_FILE);
      expectFile(CSV_FILE);

      await selectFile(CSV_FILE);
      expectFile(CSV_FILE);

      await selectFile(TSV_FILE);
      expectFile(TSV_FILE);
    });

    it("rejects a file that is too large", async () => {
      setup();

      await selectFile(LARGE_FILE);

      expectError(TOO_LARGE_ERROR);
    });
  });

  describe("drop zone", () => {
    it("accepts a file, the same file again, and then another file", async () => {
      setup();

      await dropFiles([CSV_FILE], CSV_FILE.name);
      expectFile(CSV_FILE);

      await dropFiles([CSV_FILE], CSV_FILE.name);
      expectFile(CSV_FILE);

      await dropFiles([TSV_FILE], TSV_FILE.name);
      expectFile(TSV_FILE);
    });

    it.each([
      {
        name: "multiple files",
        files: [CSV_FILE, TSV_FILE],
        error: MULTIPLE_FILES_ERROR,
      },
      {
        name: "an unsupported file type",
        files: [MP3_FILE],
        error: FILE_TYPE_ERROR,
      },
      {
        name: "a file that is too large",
        files: [LARGE_FILE],
        error: TOO_LARGE_ERROR,
      },
    ])("rejects $name", async ({ files, error }) => {
      setup();

      await dropFiles(files, error);

      expectError(error);
    });
  });

  describe("switching between the file input and the drop zone", () => {
    it("replaces the selected file with the dropped one", async () => {
      setup();
      await selectFile(CSV_FILE);

      await dropFiles([TSV_FILE], TSV_FILE.name);

      expectFile(TSV_FILE);
    });

    it("replaces the selected file with a drop error", async () => {
      setup();
      await selectFile(CSV_FILE);

      await dropFiles([CSV_FILE, TSV_FILE], MULTIPLE_FILES_ERROR);

      expectError(MULTIPLE_FILES_ERROR);
    });

    it("replaces a file input error with a drop error, and then with a file", async () => {
      setup();
      await selectFile(LARGE_FILE);

      await dropFiles([CSV_FILE, TSV_FILE], MULTIPLE_FILES_ERROR);
      expectError(MULTIPLE_FILES_ERROR);

      await dropFiles([TSV_FILE], TSV_FILE.name);
      expectFile(TSV_FILE);
    });

    it("replaces the dropped file with the selected one", async () => {
      setup();
      await dropFiles([TSV_FILE], TSV_FILE.name);

      await selectFile(CSV_FILE);

      expectFile(CSV_FILE);
    });

    it("replaces the dropped file with a file input error", async () => {
      setup();
      await dropFiles([TSV_FILE], TSV_FILE.name);

      await selectFile(LARGE_FILE);

      expectError(TOO_LARGE_ERROR);
    });

    it("replaces a drop error with a file input error, and then with a file", async () => {
      setup();
      await dropFiles([CSV_FILE, TSV_FILE], MULTIPLE_FILES_ERROR);

      await selectFile(LARGE_FILE);
      expectError(TOO_LARGE_ERROR);

      await selectFile(CSV_FILE);
      expectFile(CSV_FILE);
    });
  });
});

async function selectFile(file: File) {
  await userEvent.upload(
    screen.getByTestId("add-data-modal-upload-csv-input"),
    file,
  );
}

async function dropFiles(files: File[], expectedText: string) {
  fireEvent.drop(screen.getByTestId("add-data-modal-csv-dropzone"), {
    dataTransfer: { files, types: ["Files"] },
  });
  expect(await screen.findByText(expectedText)).toBeInTheDocument();
}

function expectFile(file: File) {
  expect(screen.getByText(file.name)).toBeInTheDocument();
  expect(screen.getByRole("button", { name: "Upload" })).toBeEnabled();
}

function expectError(error: string) {
  expect(screen.getByText(error)).toBeInTheDocument();
  expect(screen.getByRole("button", { name: "Upload" })).toBeDisabled();
}
