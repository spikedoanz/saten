import React, {
  forwardRef,
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import {StyleSheet, Text, View, type LayoutChangeEvent, type ViewStyle} from "react-native";
import {Gesture, GestureDetector} from "react-native-gesture-handler";
import Animated, {
  Easing as ReanimatedEasing,
  cancelAnimation,
  runOnJS,
  useAnimatedStyle,
  useReducedMotion,
  useSharedValue,
  withDelay,
  withSpring,
  withTiming,
} from "react-native-reanimated";
import * as GatenHaptics from "../../native/GatenHaptics";
import {
  getFrequentSwipeTips,
  markFrequentSwipeUsed,
  type FrequentSwipeTips,
} from "../../native/GatenAppInfo";
import {Icon} from "../components";
import {holdPager} from "../pagerHold";
import {useTheme} from "../theme";
import {PAGE_EASING_REANIMATED, spacing, typeScale} from "../tokens";
import {
  FREQUENT_COLLAPSE_MS,
  FREQUENT_SLIDE_MAX_MS,
  FREQUENT_SWIPE_ACTIVATE_X,
  FREQUENT_SWIPE_FAIL_Y,
  frequentEnterMotion,
  frequentSwipeArmed,
  frequentSwipeOffset,
  frequentSwipeRelease,
  type FrequentEnterMotion,
  type FrequentRowEnter,
  type FrequentSwipeActions,
} from "../search/frequentLookups";

const SETTLE_SPRING = {mass: 1, stiffness: 520, damping: 46, overshootClamping: true} as const;
const SLIDE_OUT_EASING = ReanimatedEasing.out(ReanimatedEasing.cubic);
const UNCONSTRAINED_HEIGHT = 9999;
const NEWCOMER_SHIFT_Y = 12;

let storedTips: FrequentSwipeTips | null = null;

export function useFrequentSwipeTips() {
  const [tips, setTips] = useState<FrequentSwipeTips | null>(storedTips);
  useEffect(() => {
    if (storedTips != null) return;
    let live = true;
    getFrequentSwipeTips().then(
      (read) => {
        storedTips = storedTips ?? {swiped: read.swiped};
        if (live) setTips(storedTips);
      },
      (error: unknown) => console.warn("Could not read the swipe tips", error),
    );
    return () => {
      live = false;
    };
  }, []);
  const markSwiped = useCallback(() => {
    if (storedTips?.swiped) return;
    storedTips = {swiped: true};
    setTips(storedTips);
    void markFrequentSwipeUsed().catch((error: unknown) =>
      console.warn("Could not store the first swipe", error),
    );
  }, []);
  return {tips, markSwiped};
}

export interface FrequentSwipeRowHandle {
  leave: (outcome: "add" | "remove") => void;
}

export interface FrequentSwipeRowProps {
  actions: FrequentSwipeActions;
  enter: FrequentRowEnter;
  rollbackVersion: number;
  dividerStyle?: ViewStyle;
  footer?: ReactNode;
  onLeaveStart?: (outcome: "add" | "remove") => void;
  onLeaveComplete: (outcome: "add" | "remove", fromSwipe: boolean) => void;
  onLeavingChange?: (leaving: boolean) => void;
  children: ReactNode;
}

export const FrequentSwipeRow = forwardRef<FrequentSwipeRowHandle, FrequentSwipeRowProps>(function FrequentSwipeRow(
  {
    actions,
    enter,
    rollbackVersion,
    dividerStyle,
    footer,
    onLeaveStart,
    onLeaveComplete,
    onLeavingChange,
    children,
  },
  ref,
) {
  const {colors} = useTheme();
  const reducedMotion = useReducedMotion();
  const initialMotionRef = useRef<FrequentEnterMotion>(frequentEnterMotion(enter, reducedMotion));
  const initialMotion = initialMotionRef.current;

  const [activeEnter, setActiveEnter] = useState<{id: number; motion: FrequentEnterMotion}>(() => ({
    id: initialMotion.kind === "instant" ? 0 : 1,
    motion: initialMotion,
  }));
  const [isExpanding, setIsExpanding] = useState(() => initialMotion.kind !== "instant");
  const [measuredSize, setMeasuredSize] = useState<{width: number; height: number}>({width: 0, height: 0});
  const [leaving, setLeaving] = useState(false);

  const width = useSharedValue(0);
  const measuredHeight = useSharedValue(0);
  const offset = useSharedValue(0);
  const armed = useSharedValue(false);
  const maxHeight = useSharedValue(UNCONSTRAINED_HEIGHT);
  const expandHeight = useSharedValue(0);
  const enterOpacity = useSharedValue(initialMotion.kind === "instant" ? 1 : 0);
  const enterTranslateY = useSharedValue(initialMotion.kind === "fadeSlideUp" ? NEWCOMER_SHIFT_Y : 0);
  const panelOpacity = useSharedValue(1);
  const showPanels = useSharedValue(initialMotion.kind === "instant");
  const leavingSV = useSharedValue(false);

  const release = useRef<(() => void) | null>(null);
  const hold = useCallback(() => {
    release.current?.();
    release.current = holdPager();
  }, []);
  const letGo = useCallback(() => {
    release.current?.();
    release.current = null;
  }, []);
  useEffect(() => letGo, [letGo]);

  const leavePendingRef = useRef<{outcome: "add" | "remove"; fromSwipe: boolean} | null>(null);
  const onLeaveCompleteRef = useRef(onLeaveComplete);
  onLeaveCompleteRef.current = onLeaveComplete;

  useEffect(
    () => () => {
      const pending = leavePendingRef.current;
      if (pending != null) {
        leavePendingRef.current = null;
        onLeaveCompleteRef.current(pending.outcome, pending.fromSwipe);
      }
    },
    [],
  );

  const startedEnterIdRef = useRef(0);
  const enterPartsRef = useRef<{id: number; expandDone: boolean; slideDone: boolean}>({
    id: 0,
    expandDone: false,
    slideDone: false,
  });

  const maybeFinishExpand = useCallback(
    (id: number, part: "expand" | "slide") => {
      if (startedEnterIdRef.current !== id) return;
      if (enterPartsRef.current.id !== id) {
        enterPartsRef.current = {id, expandDone: false, slideDone: false};
      }
      if (part === "expand") enterPartsRef.current.expandDone = true;
      else enterPartsRef.current.slideDone = true;
      if (enterPartsRef.current.expandDone && enterPartsRef.current.slideDone) {
        showPanels.value = true;
        maxHeight.value = UNCONSTRAINED_HEIGHT;
        setIsExpanding(false);
      }
    },
    [maxHeight, showPanels],
  );

  useEffect(() => {
    if (!isExpanding) return;
    const {motion, id} = activeEnter;
    if (motion.kind === "instant") {
      showPanels.value = true;
      setIsExpanding(false);
      return;
    }
    if (measuredSize.height <= 0) return;
    if (motion.kind === "expandSlideIn" && measuredSize.width <= 0) return;

    const alreadyStarted = startedEnterIdRef.current === id;
    if (motion.kind === "fadeSlideUp") {
      if (!alreadyStarted) {
        startedEnterIdRef.current = id;
        enterPartsRef.current = {id, expandDone: false, slideDone: true};
        enterOpacity.value = withTiming(1, {duration: motion.durationMs, easing: PAGE_EASING_REANIMATED});
        enterTranslateY.value = withTiming(0, {duration: motion.durationMs, easing: PAGE_EASING_REANIMATED});
      }
      expandHeight.value = withTiming(
        measuredSize.height,
        {duration: motion.durationMs, easing: PAGE_EASING_REANIMATED},
        (finished) => {
          "worklet";
          if (finished) runOnJS(maybeFinishExpand)(id, "expand");
        },
      );
      return;
    }

    if (!alreadyStarted) {
      startedEnterIdRef.current = id;
      enterPartsRef.current = {id, expandDone: false, slideDone: false};
      offset.value = motion.direction * measuredSize.width;
      enterOpacity.value = withDelay(
        motion.slideDelayMs,
        withTiming(1, {duration: Math.round(motion.slideMs * 0.7), easing: PAGE_EASING_REANIMATED}),
      );
      offset.value = withDelay(
        motion.slideDelayMs,
        withTiming(0, {duration: motion.slideMs, easing: PAGE_EASING_REANIMATED}, (finished) => {
          "worklet";
          if (finished) runOnJS(maybeFinishExpand)(id, "slide");
        }),
      );
    }
    expandHeight.value = withTiming(
      measuredSize.height,
      {duration: motion.expandMs, easing: PAGE_EASING_REANIMATED},
      (finished) => {
        "worklet";
        if (finished) runOnJS(maybeFinishExpand)(id, "expand");
      },
    );
  }, [
    activeEnter,
    enterOpacity,
    enterTranslateY,
    expandHeight,
    isExpanding,
    maybeFinishExpand,
    measuredSize.height,
    measuredSize.width,
    offset,
    showPanels,
  ]);

  const lastRollbackVersionRef = useRef(rollbackVersion);
  useEffect(() => {
    if (rollbackVersion === lastRollbackVersionRef.current) return;
    lastRollbackVersionRef.current = rollbackVersion;
    leavePendingRef.current = null;
    leavingSV.value = false;
    setLeaving(false);
    onLeavingChange?.(false);
    cancelAnimation(offset);
    cancelAnimation(maxHeight);
    cancelAnimation(expandHeight);
    cancelAnimation(enterOpacity);
    cancelAnimation(enterTranslateY);
    cancelAnimation(panelOpacity);
    panelOpacity.value = 1;
    maxHeight.value = UNCONSTRAINED_HEIGHT;
    const motion = frequentEnterMotion({kind: "rollback"}, reducedMotion);
    if (motion.kind === "instant") {
      offset.value = 0;
      enterOpacity.value = 1;
      enterTranslateY.value = 0;
      showPanels.value = true;
      setIsExpanding(false);
      return;
    }
    showPanels.value = false;
    expandHeight.value = 0;
    enterOpacity.value = 0;
    enterTranslateY.value = 0;
    setIsExpanding(true);
    setActiveEnter((prev) => ({id: prev.id + 1, motion}));
  }, [
    enterOpacity,
    enterTranslateY,
    expandHeight,
    leavingSV,
    maxHeight,
    offset,
    onLeavingChange,
    panelOpacity,
    reducedMotion,
    rollbackVersion,
    showPanels,
  ]);

  const tick = useCallback(() => {
    void GatenHaptics.play("tick").catch(() => {});
  }, []);

  const beginLeaveJS = useCallback(
    (outcome: "add" | "remove", fromSwipe: boolean) => {
      leavePendingRef.current = {outcome, fromSwipe};
      setLeaving(true);
      onLeavingChange?.(true);
      onLeaveStart?.(outcome);
    },
    [onLeaveStart, onLeavingChange],
  );

  const finishLeaveJS = useCallback(
    (outcome: "add" | "remove", fromSwipe: boolean) => {
      if (leavePendingRef.current == null) return;
      leavePendingRef.current = null;
      onLeaveComplete(outcome, fromSwipe);
    },
    [onLeaveComplete],
  );

  const animateLeave = useCallback(
    (
      outcome: "add" | "remove",
      direction: 1 | -1,
      slideMs: number,
      collapseMs: number,
      fromSwipe: boolean,
    ) => {
      "worklet";
      showPanels.value = true;
      panelOpacity.value = 1;
      const targetX = direction * width.value;
      offset.value = withTiming(targetX, {duration: slideMs, easing: SLIDE_OUT_EASING}, (slideFinished) => {
        "worklet";
        if (!slideFinished) return;
        const h = measuredHeight.value;
        if (h <= 0 || collapseMs <= 0) {
          runOnJS(finishLeaveJS)(outcome, fromSwipe);
          return;
        }
        maxHeight.value = h;
        panelOpacity.value = withTiming(0, {
          duration: Math.round(collapseMs * 0.65),
          easing: PAGE_EASING_REANIMATED,
        });
        maxHeight.value = withTiming(0, {duration: collapseMs, easing: PAGE_EASING_REANIMATED}, (collapseFinished) => {
          "worklet";
          if (collapseFinished) {
            runOnJS(finishLeaveJS)(outcome, fromSwipe);
          }
        });
      });
    },
    [finishLeaveJS, maxHeight, measuredHeight, offset, panelOpacity, showPanels, width],
  );

  useImperativeHandle(
    ref,
    () => ({
      leave: (outcome: "add" | "remove") => {
        if (leavingSV.value || isExpanding) return;
        if (outcome === "add" && actions.right !== "add") return;
        if (outcome === "remove" && !actions.left) return;
        const direction: 1 | -1 = outcome === "add" ? 1 : -1;
        leavingSV.value = true;
        beginLeaveJS(outcome, false);
        if (reducedMotion || width.value <= 0) {
          finishLeaveJS(outcome, false);
          return;
        }
        animateLeave(outcome, direction, FREQUENT_SLIDE_MAX_MS, FREQUENT_COLLAPSE_MS, false);
      },
    }),
    [actions.left, actions.right, animateLeave, beginLeaveJS, finishLeaveJS, isExpanding, leavingSV, reducedMotion, width],
  );

  const enabled = !leaving && !isExpanding && (actions.right !== "none" || actions.left);
  const pan = useMemo(
    () =>
      Gesture.Pan()
        .enabled(enabled)
        .activeOffsetX([-FREQUENT_SWIPE_ACTIVATE_X, FREQUENT_SWIPE_ACTIVATE_X])
        .failOffsetY([-FREQUENT_SWIPE_FAIL_Y, FREQUENT_SWIPE_FAIL_Y])
        .onBegin(() => {
          "worklet";
          runOnJS(hold)();
        })
        .onUpdate((event) => {
          "worklet";
          if (leavingSV.value) return;
          showPanels.value = true;
          panelOpacity.value = 1;
          const next = frequentSwipeOffset(event.translationX, width.value, actions);
          offset.value = next;
          const nowArmed = frequentSwipeArmed(next, width.value, actions);
          if (nowArmed !== armed.value) {
            armed.value = nowArmed;
            if (nowArmed) runOnJS(tick)();
          }
        })
        .onEnd((event, success) => {
          "worklet";
          if (leavingSV.value) return;
          const releasePlan = success
            ? frequentSwipeRelease(offset.value, event.velocityX, width.value, actions, reducedMotion)
            : reducedMotion
              ? {kind: "snapBack" as const}
              : {kind: "springBack" as const};
          if (releasePlan.kind === "leave" && !armed.value) runOnJS(tick)();
          armed.value = false;
          if (releasePlan.kind === "snapBack") {
            offset.value = 0;
            return;
          }
          if (releasePlan.kind === "springBack") {
            offset.value = withSpring(0, SETTLE_SPRING);
            return;
          }
          leavingSV.value = true;
          runOnJS(beginLeaveJS)(releasePlan.outcome, true);
          if ((releasePlan.slideMs === 0 && releasePlan.collapseMs === 0) || width.value <= 0) {
            runOnJS(finishLeaveJS)(releasePlan.outcome, true);
            return;
          }
          animateLeave(
            releasePlan.outcome,
            releasePlan.direction,
            releasePlan.slideMs,
            releasePlan.collapseMs,
            true,
          );
        })
        .onFinalize(() => {
          "worklet";
          runOnJS(letGo)();
        }),
    [
      enabled,
      actions,
      width,
      offset,
      armed,
      leavingSV,
      showPanels,
      panelOpacity,
      hold,
      letGo,
      tick,
      reducedMotion,
      beginLeaveJS,
      finishLeaveJS,
      animateLeave,
    ],
  );

  const onContentLayout = useCallback(
    (event: LayoutChangeEvent) => {
      const nextWidth = event.nativeEvent.layout.width;
      const nextHeight = event.nativeEvent.layout.height;
      if (nextWidth > 0) width.value = nextWidth;
      if (nextHeight > 0) measuredHeight.value = nextHeight;
      setMeasuredSize((prev) =>
        prev.width === nextWidth && prev.height === nextHeight ? prev : {width: nextWidth, height: nextHeight},
      );
    },
    [measuredHeight, width],
  );

  const collapseSlotStyle = useAnimatedStyle(() => ({maxHeight: maxHeight.value}));
  const expandSlotStyle = useAnimatedStyle(() => ({height: expandHeight.value}));
  const contentMotionStyle = useAnimatedStyle(() => ({
    opacity: enterOpacity.value,
    transform: [{translateY: enterTranslateY.value}],
  }));
  const rowStyle = useAnimatedStyle(() => ({transform: [{translateX: offset.value}]}));
  const leftPanelStyle = useAnimatedStyle(() => ({
    width: showPanels.value ? Math.max(offset.value, 0) : 0,
    opacity: showPanels.value ? panelOpacity.value : 0,
  }));
  const rightPanelStyle = useAnimatedStyle(() => ({
    width: showPanels.value ? Math.max(-offset.value, 0) : 0,
    opacity: showPanels.value ? panelOpacity.value : 0,
  }));

  const inAnki = actions.right === "inAnki";
  return (
    <Animated.View style={[styles.slot, isExpanding ? expandSlotStyle : collapseSlotStyle]}>
      <Animated.View
        onLayout={onContentLayout}
        collapsable={false}
        style={[dividerStyle, isExpanding && styles.measuringInner, contentMotionStyle]}
      >
        <View style={styles.frame}>
          <View
            style={StyleSheet.absoluteFill}
            pointerEvents="none"
            accessibilityElementsHidden
            importantForAccessibility="no-hide-descendants"
          >
            {actions.right !== "none" ? (
              <Animated.View
                style={[
                  styles.panel,
                  styles.leftPanel,
                  {backgroundColor: inAnki ? colors.accentSubtle : colors.accent},
                  leftPanelStyle,
                ]}
              >
                <View style={styles.panelContent}>
                  <Icon
                    name={inAnki ? "check" : "add"}
                    size={20}
                    color={inAnki ? colors.onPrimaryContainer : colors.onPrimary}
                  />
                  <Text
                    numberOfLines={1}
                    ellipsizeMode="clip"
                    style={[typeScale.labelLarge, {color: inAnki ? colors.onPrimaryContainer : colors.onPrimary}]}
                  >
                    {inAnki ? "In Anki" : "Anki"}
                  </Text>
                </View>
              </Animated.View>
            ) : null}
            {actions.left ? (
              <Animated.View
                style={[styles.panel, styles.rightPanel, {backgroundColor: colors.error}, rightPanelStyle]}
              >
                <View style={styles.panelContent}>
                  <Text
                    numberOfLines={1}
                    ellipsizeMode="clip"
                    style={[typeScale.labelLarge, {color: colors.background}]}
                  >
                    Remove
                  </Text>
                </View>
              </Animated.View>
            ) : null}
          </View>
          <GestureDetector gesture={pan}>
            <Animated.View style={[{backgroundColor: colors.background}, rowStyle]}>{children}</Animated.View>
          </GestureDetector>
        </View>
        {footer}
      </Animated.View>
    </Animated.View>
  );
});

const styles = StyleSheet.create({
  slot: {overflow: "hidden"},
  measuringInner: {position: "absolute", top: 0, left: 0, right: 0},
  frame: {overflow: "hidden"},
  panel: {position: "absolute", top: 0, bottom: 0, overflow: "hidden", justifyContent: "center"},
  leftPanel: {left: 0, alignItems: "flex-start", paddingLeft: spacing.l},
  rightPanel: {right: 0, alignItems: "flex-end", paddingRight: spacing.l},
  panelContent: {flexDirection: "row", alignItems: "center", gap: spacing.xs},
});
