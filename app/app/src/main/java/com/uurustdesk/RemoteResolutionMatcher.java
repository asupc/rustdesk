package com.uurustdesk;

import java.util.List;

/** 为独立 Android 客户端计算跟随控制端时的目标尺寸并匹配远端分辨率。 */
final class RemoteResolutionMatcher {
    private RemoteResolutionMatcher() {}

    /**
     * 根据控制端屏幕尺寸、会话横竖屏状态及多窗口状态计算跟随控制端的目标分辨率。
     */
    static int[] targetControllerSize(
            int screenWidth,
            int screenHeight,
            boolean portraitSession,
            boolean inMultiWindowMode) {
        if (screenWidth <= 0 || screenHeight <= 0) return null;
        if (inMultiWindowMode) {
            return new int[]{screenWidth, screenHeight};
        }
        int shortSide = Math.min(screenWidth, screenHeight);
        int longSide = Math.max(screenWidth, screenHeight);
        return portraitSession
                ? new int[]{shortSide, longSide}
                : new int[]{longSide, shortSide};
    }

    /**
     * 在远端支持的分辨率列表中挑选最匹配控制端目标分辨率的索引；无可用分辨率时返回 -1。
     */
    static int matchBestIndex(
            int controllerWidth,
            int controllerHeight,
            List<int[]> supported) {
        if (controllerWidth <= 0 || controllerHeight <= 0 || supported == null || supported.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < supported.size(); i++) {
            int[] mode = supported.get(i);
            if (mode != null && mode.length >= 2
                    && mode[0] == controllerWidth && mode[1] == controllerHeight) {
                return i;
            }
        }

        boolean targetLandscape = controllerWidth >= controllerHeight;
        boolean hasSameOrientation = false;
        for (int[] mode : supported) {
            if (mode != null && mode.length >= 2 && mode[0] > 0 && mode[1] > 0
                    && (mode[0] >= mode[1]) == targetLandscape) {
                hasSameOrientation = true;
                break;
            }
        }

        double targetRatio = (double) controllerWidth / controllerHeight;
        int bestIndex = -1;
        double bestScore = Double.POSITIVE_INFINITY;
        long bestArea = -1;
        int bestWidth = -1;

        for (int i = 0; i < supported.size(); i++) {
            int[] mode = supported.get(i);
            if (mode == null || mode.length < 2 || mode[0] <= 0 || mode[1] <= 0) continue;
            if (hasSameOrientation && (mode[0] >= mode[1]) != targetLandscape) continue;

            double candidateRatio = (double) mode[0] / mode[1];
            double ratioDiff = Math.abs(Math.log(candidateRatio / targetRatio));
            double scaleDiff = Math.abs(Math.log((double) mode[0] / controllerWidth))
                    + Math.abs(Math.log((double) mode[1] / controllerHeight));
            double oversizePenalty = (mode[0] > controllerWidth || mode[1] > controllerHeight) ? 0.35 : 0.0;
            double score = ratioDiff * 1.5 + scaleDiff + oversizePenalty;
            long area = (long) mode[0] * mode[1];

            if (bestIndex < 0) {
                bestIndex = i;
                bestScore = score;
                bestArea = area;
                bestWidth = mode[0];
                continue;
            }
            double scoreDiff = Math.abs(score - bestScore);
            if (scoreDiff < 1e-6) {
                if (area > bestArea || (area == bestArea && mode[0] > bestWidth)) {
                    bestIndex = i;
                    bestScore = score;
                    bestArea = area;
                    bestWidth = mode[0];
                }
            } else if (score < bestScore) {
                bestIndex = i;
                bestScore = score;
                bestArea = area;
                bestWidth = mode[0];
            }
        }
        return bestIndex;
    }
}
