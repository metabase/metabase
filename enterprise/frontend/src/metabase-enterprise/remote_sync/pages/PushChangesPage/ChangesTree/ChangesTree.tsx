import { useState } from "react";
import { t } from "ttag";

import { Tree } from "metabase/common/components/tree";
import { getAllExpandableIds } from "metabase/common/components/tree/utils";
import type { RemoteSyncDirtyItemKey } from "metabase-types/api";

import { ChangesTreeNode } from "./ChangesTreeNode";
import {
  type ChangesTreeNodeData,
  type ChangesTreeNodeItem,
  getSelectedNodeId,
} from "./utils";

type ChangesTreeProps = {
  nodes: ChangesTreeNodeItem[];
  selectedKey: RemoteSyncDirtyItemKey | undefined;
  onSelect: (key: RemoteSyncDirtyItemKey) => void;
};

export function ChangesTree({
  nodes,
  selectedKey,
  onSelect,
}: ChangesTreeProps) {
  const [clickedNodeId, setClickedNodeId] = useState<
    ChangesTreeNodeItem["id"] | null
  >(null);

  const handleSelect = (node: ChangesTreeNodeItem) => {
    if (node.data?.change) {
      setClickedNodeId(node.id);
      onSelect(node.data.change.key);
    }
  };

  return (
    <Tree<ChangesTreeNodeData>
      role="tree"
      aria-label={t`Changes`}
      data={nodes}
      selectedId={getSelectedNodeId(nodes, selectedKey, clickedNodeId)}
      initialExpandedIds={getAllExpandableIds(nodes)}
      TreeNode={ChangesTreeNode}
      onSelect={handleSelect}
    />
  );
}
