import type { FileRejection } from "react-dropzone";
import { match } from "ts-pattern";
import { t } from "ttag";

export function getFileTooLargeMessage() {
  return t`Sorry, this file is too large`;
}

export function getFileRejectionMessage(rejections: FileRejection[]) {
  if (rejections.length > 1) {
    return t`Please upload files individually`;
  }
  return match(rejections[0]?.errors[0]?.code)
    .with("file-invalid-type", () => t`Sorry, this file type is not supported`)
    .with("file-too-large", () => getFileTooLargeMessage())
    .otherwise(() => t`An error has occurred`);
}
