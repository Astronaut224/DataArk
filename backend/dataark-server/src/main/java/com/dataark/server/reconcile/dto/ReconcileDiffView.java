package com.dataark.server.reconcile.dto;

/** 一条可复现差异样本。 */
public record ReconcileDiffView(
        long id,
        String kind,
        String keyValue,
        String columnName,
        String sourceValue,
        String sinkValue) {
}
