import { useMemo } from "react";

import { useListCollectionsQuery, useListSnippetsQuery } from "metabase/api";
import { isRootCollection } from "metabase/common/collections/utils";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import type { TreeItem } from "metabase/data-studio/common/types";
import { useSelector } from "metabase/redux";
import type { Collection } from "metabase-types/api";

import { buildActiveSnippetTree, buildArchivedSnippetTree } from "./utils";

export const useBuildSnippetTree = ({ archived = false } = {}): {
  isLoading: boolean;
  tree: TreeItem[];
  rootCollection?: Collection;
  error?: unknown;
} => {
  const {
    data: snippets,
    isLoading: loadingSnippets,
    isFetching: fetchingSnippets,
    error,
  } = useListSnippetsQuery({ archived }, { refetchOnMountOrArgChange: true });
  const {
    data: snippetCollections,
    isLoading: loadingCollections,
    isFetching: fetchingCollections,
  } = useListCollectionsQuery(
    {
      namespace: "snippets",
      archived,
    },
    { refetchOnMountOrArgChange: true },
  );
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  return useMemo(() => {
    if (
      loadingSnippets ||
      fetchingSnippets ||
      loadingCollections ||
      fetchingCollections ||
      !snippets ||
      !snippetCollections
    ) {
      return {
        isLoading: true,
        tree: [],
        error,
      };
    }

    return {
      isLoading: false,
      error,
      rootCollection: snippetCollections.find(isRootCollection),
      tree: archived
        ? buildArchivedSnippetTree(snippetCollections, snippets)
        : buildActiveSnippetTree(
            snippetCollections,
            snippets,
            !isRemoteSyncReadOnly,
          ),
    };
  }, [
    loadingSnippets,
    fetchingSnippets,
    loadingCollections,
    fetchingCollections,
    snippets,
    snippetCollections,
    error,
    archived,
    isRemoteSyncReadOnly,
  ]);
};
