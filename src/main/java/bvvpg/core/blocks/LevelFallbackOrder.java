/*-
 * #%L
 * Volume rendering of bdv datasets with gamma and transparency option
 * %%
 * Copyright (C) 2022 - 2026 Cell Biology, Neurobiology and Biophysics Department of Utrecht University.
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package bvvpg.core.blocks;

import java.util.Arrays;

/**
 * Implemented by (the level-0 image of) a multi-resolution source to choose which resolution
 * levels a block may be shown from, and in which order, when its best level is not available.
 * <p>
 * Without it, BVV tries the best level and then coarser ones only. Data that is still being
 * written often has full resolution first and the coarser levels later; an order that also
 * lists finer levels then shows that data instead of nothing. Finer levels are used only as far
 * as the LUT and texture cache allow (see VolumeBlocks), and only where the best level and the
 * coarser levels in the list are missing.
 */
public interface LevelFallbackOrder
{
	/**
	 * @param bestLevel
	 *            the level the view needs for this block
	 * @param numLevels
	 *            number of resolution levels of the source
	 * @return levels to try, in order (usually starting with {@code bestLevel})
	 */
	int[] levelsToTry( int bestLevel, int numLevels );

	/** BVV's default: best level, then coarser ones */
	static int[] coarserOnly( final int bestLevel, final int numLevels )
	{
		final int[] levels = new int[ numLevels - bestLevel ];
		for ( int i = 0; i < levels.length; ++i )
			levels[ i ] = bestLevel + i;
		return levels;
	}

	/** best level, then coarser ones, then finer ones (closest first) */
	static int[] coarserThenFiner( final int bestLevel, final int numLevels )
	{
		final int[] levels = Arrays.copyOf( coarserOnly( bestLevel, numLevels ), numLevels );
		for ( int i = 0; i < bestLevel; ++i )
			levels[ numLevels - bestLevel + i ] = bestLevel - 1 - i;
		return levels;
	}
}
