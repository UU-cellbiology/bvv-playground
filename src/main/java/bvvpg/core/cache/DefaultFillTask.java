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
package bvvpg.core.cache;

import static bvvpg.core.cache.TextureCache.ContentState.COMPLETE;
import static bvvpg.core.cache.TextureCache.ContentState.INCOMPLETE;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

public class DefaultFillTask implements FillTask
{
	final ImageBlockKey< ? > key;

	final Predicate< UploadBuffer > fill;

	final BooleanSupplier containsData;

	final IntSupplier numLoadedCells;

	/**
	 * {@code fill.test()} fills buffer and returns whether block data was
	 * complete
	 */
	public DefaultFillTask( final ImageBlockKey< ? > key, final Predicate< UploadBuffer > fill, final BooleanSupplier containsData )
	{
		this( key, fill, containsData, () -> -1 );
	}

	/**
	 * @param numLoadedCells
	 *            counts the loaded source cells under the block (see {@link FillTask#numLoadedCells()})
	 */
	public DefaultFillTask( final ImageBlockKey< ? > key, final Predicate< UploadBuffer > fill, final BooleanSupplier containsData, final IntSupplier numLoadedCells )
	{
		this.key = key;
		this.fill = fill;
		this.containsData = containsData;
		this.numLoadedCells = numLoadedCells;
	}

	@Override
	public int numLoadedCells()
	{
		return numLoadedCells.getAsInt();
	}

	@Override
	public ImageBlockKey< ? > getKey()
	{
		return key;
	}

	@Override
	public boolean containsData()
	{
		return containsData.getAsBoolean();
	}

	@Override
	public void fill( final UploadBuffer buffer )
	{
		// count before copying: a cell that arrives in between makes the count too low,
		// which only causes one more upload later, never a missed one
		buffer.setLoadedCells( numLoadedCells.getAsInt() );
		final boolean complete = fill.test( buffer );
		buffer.setContentState( complete ? COMPLETE : INCOMPLETE );
	}
}
