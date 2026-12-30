import { type ChangeEvent, useCallback, useRef, useState } from "react";
import { type FileRejection, useDropzone } from "react-dropzone";

import { getComposedDragProps } from "metabase/common/collections/dropzone";
import { MAX_UPLOAD_SIZE } from "metabase/redux/uploads";

import { getFileRejectionMessage, getFileTooLargeMessage } from "./utils";

const ACCEPTED_FILE_TYPES = {
  "text/csv": [".csv"],
  "text/tab-separated-values": [".tsv"],
};

type CsvFileState = {
  file: File | null;
  error: string | null;
};

const EMPTY_STATE: CsvFileState = { file: null, error: null };

export function useCsvFile() {
  const [{ file, error }, setState] = useState(EMPTY_STATE);
  const inputRef = useRef<HTMLInputElement>(null);

  const handleDrop = useCallback(
    (acceptedFiles: File[], rejections: FileRejection[]) => {
      if (rejections.length > 0) {
        setState({ file: null, error: getFileRejectionMessage(rejections) });
      } else if (acceptedFiles.length === 1) {
        setState({ file: acceptedFiles[0], error: null });
      }
    },
    [],
  );

  const { getRootProps, isDragActive } = useDropzone({
    onDrop: handleDrop,
    maxFiles: 1,
    maxSize: MAX_UPLOAD_SIZE,
    noClick: true,
    noDragEventsBubbling: true,
    accept: ACCEPTED_FILE_TYPES,
  });

  const handleInputChange = (event: ChangeEvent<HTMLInputElement>) => {
    const selectedFile = event.target.files?.[0];
    if (!selectedFile) {
      return;
    }
    if (selectedFile.size > MAX_UPLOAD_SIZE) {
      setState({ file: null, error: getFileTooLargeMessage() });
      return;
    }
    setState({ file: selectedFile, error: null });

    // reset the input so that the same file can be uploaded again
    event.target.value = "";
  };

  const handleClear = () => setState(EMPTY_STATE);

  return {
    file,
    error,
    inputRef,
    dropZoneProps: getComposedDragProps(getRootProps()),
    isDragActive,
    handleInputChange,
    handleClear,
  };
}
