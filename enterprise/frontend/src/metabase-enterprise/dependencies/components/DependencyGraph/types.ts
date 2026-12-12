import type { Edge, Node } from "@xyflow/react";

import type {
  DependencyId,
  DependencyNode,
  DependencyType,
} from "metabase-types/api";

import type { DependentGroupType } from "../../types";

export type EdgeId = string;
export type NodeType = Node<DependencyNode>;

export type GraphData = {
  nodes: NodeType[];
  edges: Edge[];
};

export type GraphSelection = {
  id: DependencyId;
  type: DependencyType;
  groupType?: DependentGroupType;
};

export type GraphContextType = {
  selection: GraphSelection | null;
  setSelection: (selection: GraphSelection | null) => void;
  openLinksInNewTab: boolean;
};
