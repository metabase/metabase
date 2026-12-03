import type { Kind } from "../explorer_v3/catalog";
import {
  type Dimension,
  EMPTY_MAPPING,
  type Pill,
  combineDimensions,
  pillDimensionFor,
} from "../explorer_v3/dimensions";

/** A term of the expression, a measure or a metric, with the dimensions it exposes. */
export type Component = Pill;

/** The author's matches beyond the ones made for them. */
export type Matching = {
  /** Each: component id → the id of its dimension in the match. */
  links: Record<string, string>[];
  /** Automatic matches the author took apart. */
  undone: string[];
  /** The names the author gave, by the match's key. */
  names?: Record<string, string>;
};

export const EMPTY_MATCHING: Matching = { links: [], undone: [] };

/** One dimension of each component, treated as the same thing. */
export type Match = {
  id: string;
  name: string;
  kind: Kind;
  /** By component id. */
  members: Record<string, Dimension>;
  /** Index in `links`, for a match the author made. */
  linkIndex?: number;
  /** Every component has a member, so it's a dimension of the metric. */
  isComplete: boolean;
  /** Its members, as one string: the same for as long as they are. */
  key: string;
  /** The name its author gave it. */
  customName?: string;
};

type UnnamedMatch = Omit<Match, "key" | "customName">;

const keyOf = ({ members }: UnnamedMatch) =>
  Object.entries(members)
    .map(([componentId, member]) => `${componentId}:${member.id}`)
    .sort()
    .join("|");

export type MatchResult = {
  matches: Match[];
  /** The components expose the same dimensions: nothing to match. */
  isPassThrough: boolean;
};

export function matchDimensions(
  components: Component[],
  matching: Matching,
): MatchResult {
  const combined = combineDimensions(components, EMPTY_MAPPING);
  const automatic = combined.mapped
    .filter((dimension) => !matching.undone.includes(dimension.id))
    .map(
      (dimension): UnnamedMatch => ({
        id: dimension.id,
        name: dimension.label,
        kind: dimension.kind,
        members: Object.fromEntries(
          components.flatMap((component) => {
            const own = pillDimensionFor(component, dimension);
            return own ? [[component.id, own]] : [];
          }),
        ),
        isComplete: true,
      }),
    );

  const taken = new Set(
    automatic.flatMap(({ members }) =>
      Object.entries(members).map(([id, own]) => `${id}:${own.id}`),
    ),
  );
  const manual = matching.links.flatMap((link, linkIndex): UnnamedMatch[] => {
    // A link outlives the formula: keep what the components still have.
    const members = components.flatMap((component) => {
      const own = component.dimensions.find(
        (candidate) => candidate.id === link[component.id],
      );
      return own && !taken.has(`${component.id}:${own.id}`)
        ? [{ id: component.id, own }]
        : [];
    });
    const [first] = members;
    if (members.length < 2 || !first) {
      return [];
    }
    members.forEach(({ id, own }) => taken.add(`${id}:${own.id}`));
    return [
      {
        id: `link:${linkIndex}`,
        name: first.own.label,
        kind: first.own.kind,
        members: Object.fromEntries(members.map(({ id, own }) => [id, own])),
        linkIndex,
        isComplete: members.length === components.length,
      },
    ];
  });

  return {
    matches: [...automatic, ...manual].map((match) => {
      const key = keyOf(match);
      const customName = matching.names?.[key];
      return { ...match, key, customName, name: customName ?? match.name };
    }),
    isPassThrough:
      matching.undone.length === 0 &&
      combined.suggested.length === 0 &&
      combined.unshared.length === 0,
  };
}

export const matchOf = (
  matches: Match[],
  componentId: string,
  dimensionId: string,
) => matches.find((match) => match.members[componentId]?.id === dimensionId);

/** Matches a dimension with one of another component. */
export function addMatch(
  matching: Matching,
  current: Match | undefined,
  from: { componentId: string; dimensionId: string },
  to: { componentId: string; dimensionId: string },
): Matching {
  const added = { [to.componentId]: to.dimensionId };
  if (current?.linkIndex == null) {
    return {
      ...matching,
      links: [
        ...matching.links,
        { [from.componentId]: from.dimensionId, ...added },
      ],
    };
  }
  return {
    ...matching,
    links: matching.links.map((link, index) =>
      index === current.linkIndex ? { ...link, ...added } : link,
    ),
  };
}

export const removeMatch = (matching: Matching, match: Match): Matching =>
  match.linkIndex == null
    ? { ...matching, undone: [...matching.undone, match.id] }
    : {
        ...matching,
        links: matching.links.filter((_, index) => index !== match.linkIndex),
      };

/** Automatic matches the author removed, whose dimensions aren't matched elsewhere since. */
export function removedMatches(
  components: Component[],
  matching: Matching,
): Match[] {
  const { matches } = matchDimensions(components, matching);
  return matchDimensions(components, EMPTY_MATCHING).matches.filter(
    (match) =>
      matching.undone.includes(match.id) &&
      Object.entries(match.members).every(
        ([componentId, member]) => !matchOf(matches, componentId, member.id),
      ),
  );
}

/** Names the dimension; an empty name goes back to the one it had. */
export function renameMatch(
  matching: Matching,
  match: Match,
  name: string,
): Matching {
  const { [match.key]: _, ...others } = matching.names ?? {};
  const trimmed = name.trim();
  return {
    ...matching,
    names: trimmed ? { ...others, [match.key]: trimmed } : others,
  };
}

export const restoreMatch = (matching: Matching, match: Match): Matching => ({
  ...matching,
  undone: matching.undone.filter((id) => id !== match.id),
});

/** Move the dragged dimension into the target's mapping, or extend its own. */
export function connectDimensions(
  matching: Matching,
  source: Match | undefined,
  target: Match | undefined,
  from: { componentId: string; dimensionId: string },
  to: { componentId: string; dimensionId: string },
): Matching {
  if (source && source.id === target?.id) {
    return matching;
  }
  const linkFor = (match: Match) =>
    match.linkIndex == null
      ? Object.fromEntries(
          Object.entries(match.members).map(([id, member]) => [id, member.id]),
        )
      : { ...matching.links[match.linkIndex] };
  const replaced = [source, target].filter(
    (match): match is Match => match != null,
  );
  const links = matching.links.filter(
    (_, index) => !replaced.some((match) => match.linkIndex === index),
  );
  if (source && target) {
    const remaining = linkFor(source);
    delete remaining[from.componentId];
    if (Object.keys(remaining).length >= 2) {
      links.push(remaining);
    }
  }
  const group = target ?? source;
  links.push({
    ...(group && linkFor(group)),
    [from.componentId]: from.dimensionId,
    [to.componentId]: to.dimensionId,
  });
  return {
    ...matching,
    links,
    undone: [
      ...matching.undone,
      ...replaced
        .filter((match) => match.linkIndex == null)
        .map((match) => match.id),
    ],
  };
}
