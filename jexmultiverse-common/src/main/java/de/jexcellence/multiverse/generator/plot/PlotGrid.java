package de.jexcellence.multiverse.generator.plot;

/**
 * The grid of a plot world in blocks.
 *
 * @param plotSize  edge length of one plot
 * @param roadWidth width of the road between plots
 */
public record PlotGrid(int plotSize, int roadWidth) {

    /** Blocks from the start of one plot to the start of the next. */
    public int interval() {
        return plotSize + roadWidth;
    }
}
