import { match } from "ts-pattern";
import { t } from "ttag";

import { FormTextInput } from "metabase/forms";
import type { GitSyncMode } from "metabase-types/api";

type UrlInputProps = {
  mode: GitSyncMode;
};

export function UrlInput({ mode }: UrlInputProps) {
  return (
    <FormTextInput
      name="url"
      label={getLabel(mode)}
      description={getDescription(mode)}
      placeholder={getPlaceholder(mode)}
    />
  );
}

function getLabel(mode: GitSyncMode): string {
  return match(mode)
    .with("git", () => t`Repository URL`)
    .with("file-system", () => t`Folder URL`)
    .exhaustive();
}

function getDescription(mode: GitSyncMode): string | undefined {
  return match(mode)
    .with("git", () => undefined)
    .with("file-system", () => t`The file URL of a folder on the server.`)
    .exhaustive();
}

function getPlaceholder(mode: GitSyncMode): string {
  return match(mode)
    .with("git", () => "https://git-host.example.com/yourcompany/repo.git")
    .with("file-system", () => "file:///srv/metabase")
    .exhaustive();
}
