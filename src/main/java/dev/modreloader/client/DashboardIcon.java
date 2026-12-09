package dev.modreloader.client;

import net.minecraft.client.gui.GuiGraphics;

enum DashboardIcon {
    POWER("...#...", ".#.#.#.", "#..#..#", "#.....#", "#.....#", ".#...#.", "..###.."),
    SWITCH("...#...", "..##...", ".####..", "#######", "..####.", "...##..", "...#..."),
    BROWSE(".###...", "#...#..", "#...#..", "#...#..", ".###...", ".....#.", "......#"),
    PACKAGE("..###..", ".#...#.", "#.#.#.#", "#..#..#", "#..#..#", ".#.#.#.", "..###.."),
    PLAYERS(".##.##.", ".##.##.", ".......", ".##.##.", "#.##..#", "#.#...#", "......."),
    ACTIVITY("#......", "#......", "#...#..", "#.#.#.#", "#.#.#.#", "#######", "......."),
    RESTART(".####..", "#....#.", "#....##", "#...###", "......#", ".#....#", "..####."),
    DOWNLOAD("...#...", "...#...", "...#...", ".#.#.#.", "..###..", "...#...", "#######"),
    CHECK(".......", "......#", ".....#.", "#...#..", ".#.#...", "..#....", "......."),
    CLOCK(".#####.", "#..#..#", "#..#..#", "#..###.", "#.....#", "#.....#", ".#####."),
    ALERT("...#...", "..###..", "..#.#..", ".##.##.", ".##.##.", "###.###", "#######");

    private final String[] rows;

    DashboardIcon(String... rows) {
        this.rows = rows;
    }

    void draw(GuiGraphics graphics, int x, int y, int scale, int color) {
        for (int row = 0; row < rows.length; row++) {
            for (int column = 0; column < rows[row].length(); column++) {
                if (rows[row].charAt(column) == '#') {
                    int left = x + column * scale;
                    int top = y + row * scale;
                    graphics.fill(left, top, left + scale, top + scale, color);
                }
            }
        }
    }
}
