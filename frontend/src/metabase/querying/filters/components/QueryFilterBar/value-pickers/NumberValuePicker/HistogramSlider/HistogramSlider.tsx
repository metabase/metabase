import { useMove } from "@mantine/hooks";
import { useRef } from "react";
import { t } from "ttag";

import { Box } from "metabase/ui";
import { formatNumber } from "metabase/utils/formatting";

import { type Histogram, roundToStep } from "../histogram";

import S from "./HistogramSlider.module.css";
import { type Bin, clamp, getBins, getNearestIndex, moveThumb } from "./utils";

type HistogramSliderProps = {
  histogram: Histogram;
  values: readonly number[];
  isBinSelected: (bin: Bin) => boolean;
  onChange: (values: number[], thumbIndex: number) => void;
  onChangeEnd: () => void;
};

const AXIS_FORMAT = { compact: true };

const getThumbLabel = (thumbCount: number, index: number) => {
  if (thumbCount === 1) {
    return t`Value`;
  }
  return index === 0 ? t`Minimum` : t`Maximum`;
};

export const HistogramSlider = ({
  histogram,
  values,
  isBinSelected,
  onChange,
  onChangeEnd,
}: HistogramSliderProps) => {
  const { min, max, step, counts } = histogram;
  const maxCount = Math.max(...counts);
  const positions = values.map((value) => clamp(value, min, max));
  const toShare = (value: number) => (value - min) / (max - min);
  const fillFrom = positions.length > 1 ? Math.min(...positions) : min;
  const fillTo = Math.max(...positions);
  const activeIndexRef = useRef<number | null>(null);

  const { ref } = useMove<HTMLDivElement>(
    ({ x }) => {
      const value = clamp(roundToStep(min + x * (max - min), step), min, max);
      const thumbIndex =
        activeIndexRef.current ?? getNearestIndex(positions, value);
      activeIndexRef.current = thumbIndex;
      onChange(moveThumb(positions, thumbIndex, value), thumbIndex);
    },
    {
      // useMove delays onChange to the next frame, so on a quick click
      // onScrubEnd can run before it. Wait for the last value.
      onScrubEnd: () =>
        requestAnimationFrame(() => {
          activeIndexRef.current = null;
          onChangeEnd();
        }),
    },
  );

  return (
    <Box className={S.root}>
      <Box className={S.histogram} aria-hidden>
        {getBins(histogram).map((bin, index) => (
          <Box
            key={index}
            className={S.bin}
            data-selected={isBinSelected(bin) || undefined}
            style={{ "--bin-share": counts[index] / maxCount }}
          />
        ))}
      </Box>
      <Box ref={ref} className={S.slider} data-testid="histogram-slider">
        <Box className={S.track}>
          <Box
            className={S.fill}
            style={{
              "--fill-from": toShare(fillFrom),
              "--fill-to": toShare(fillTo),
            }}
          />
        </Box>
        {positions.map((position, index) => (
          <Box
            key={index}
            className={S.thumb}
            role="slider"
            aria-label={getThumbLabel(positions.length, index)}
            aria-valuemin={min}
            aria-valuemax={max}
            aria-valuenow={position}
            style={{ "--thumb-share": toShare(position) }}
          />
        ))}
      </Box>
      <Box className={S.axis} aria-hidden>
        <span>{formatNumber(min, AXIS_FORMAT)}</span>
        <span>{formatNumber((min + max) / 2, AXIS_FORMAT)}</span>
        <span>{formatNumber(max, AXIS_FORMAT)}</span>
      </Box>
    </Box>
  );
};
