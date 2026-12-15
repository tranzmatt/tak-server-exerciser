package io.github.tranzmatt.takfeeds.core;

/** A circle (centre and radius) that feeds fetch data for. */
public record Area(String name, double lat, double lon, double radiusKm) {}
