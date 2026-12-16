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
package bvvpg.core.render;

import bdv.util.volatiles.VolatileView;
import bvvpg.core.blocks.LevelFallbackOrder;
import bvvpg.core.blocks.PartialTileUpload;

import bvvpg.core.blockmath.FindRequiredBlocks;
import bvvpg.core.blockmath.MipmapSizes;
import bvvpg.core.blockmath.RequiredBlock;
import bvvpg.core.blockmath.RequiredBlocks;
import bvvpg.core.cache.CacheSpec;
import bvvpg.core.cache.DefaultFillTask;
import bvvpg.core.cache.FillTask;
import bvvpg.core.cache.ImageBlockKey;
import bvvpg.core.cache.TextureCache;
import bvvpg.core.cache.UploadBuffer;
import bvvpg.core.multires.ResolutionLevel3D;
import bvvpg.core.util.MatrixMath;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import net.imglib2.Interval;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.util.LinAlgHelpers;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import bvvpg.core.blocks.TileAccess;
import bvvpg.core.multires.MultiResolutionStack3D;

/**
 * For setting up the volume for one frame, call methods in this order:
 * <ol>
 *     <li>{@link #init(MultiResolutionStack3D, TextureCache, int, Matrix4fc)}</li>
 *     <li>{@link #getFillTasks()}</li>
 *     <li>{@link #makeLut(int)}</li>
 * </ol>
 * {@link #getLutBlockScales(int)} can be called at any point after {@code init()}.
 * <p>
 * For the next frame start over with {@code init()}.
 */
public class VolumeBlocks
{
	private final LookupTextureARGB lut;
	private final TileAccess.Cache tileAccess;
	private final MipmapSizes sizes;

	public VolumeBlocks()
	{
		this.lut = new LookupTextureARGB();
		this.tileAccess = new TileAccess.Cache();
		this.sizes = new MipmapSizes();
	}

	private MultiResolutionStack3D< ? > multiResolutionStack;
	private TextureCache textureCache;
	private CacheSpec cacheSpec;

	/** {@code projection * view * model} matrix */
	final Matrix4f pvm = new Matrix4f();

	/**
	 * Chosen base resolution level for rendering the volume.
	 * Every block in the volumes LUT is at this level or higher (coarser).
	 */
	private int baseLevel;

	/**
	 * Volume blocks at {@link #baseLevel} that should make it into the LUT (at {@code baseLevel} or higher).
	 */
	private RequiredBlocks requiredBlocks;

	/**
	 * For stacks with a {@link LevelFallbackOrder} that lists finer levels: how many levels
	 * the LUT base level may be lowered below what the view needs, so that finer levels can
	 * stand in for coarser ones that are not written yet (e.g. a pyramid built after acquisition).
	 */
	public static int MAX_FINER_LEVELS = 3;

	/** whether the current stack uses the ordered level choice: it has a {@link LevelFallbackOrder} or is marked {@link PartialTileUpload} */
	private boolean finerFallback;

	/** per best level: the levels to try, from the stack's {@link LevelFallbackOrder}; computed in init */
	private int[][] levelOrder;

	/** base level the view needs, before lowering it for finer fallback */
	private int viewBaseLevel;

	/** current lowering of the base level below {@link #viewBaseLevel}; adapted every frame */
	private int finerBaseOffset;

	/** whether the renderer raised the base level this frame (too many tiles for the texture cache) */
	private boolean baseRaisedByRenderer;

	/** after the renderer had to raise the base level, {@link #finerBaseOffset} stays at most this... */
	private int overflowOffsetLimit = Integer.MAX_VALUE;

	/** ...for this many more frames, so that lowering and raising do not alternate every frame */
	private int overflowLimitFrames = 0;

	/** frames to keep the limit after the texture cache overflowed */
	public static int OVERFLOW_COOLDOWN_FRAMES = 120;

	/**
	 * At most this many LUT texels for a volume whose base level is lowered for finer fallback.
	 * Lowering the base by k levels makes the LUT of the whole visible region up to 8^k times larger,
	 * and it is rebuilt and uploaded every frame.
	 */
	public static int MAX_FALLBACK_LUT_TEXELS = 8_000_000;

	/** LUT width/height limit (GL_MAX_3D_TEXTURE_SIZE), set by the renderer */
	private int lutMaxDimension = 2048;

	/** LUT depth limit: this volume's share of GL_MAX_3D_TEXTURE_SIZE, as the LUTs of all volumes are stacked along z */
	private int lutMaxDepth = 2048;

	/** stack of the previous frame, to keep {@link #finerBaseOffset} per source */
	private MultiResolutionStack3D< ? > previousStack;

	/** this frame: finest level below the base where probing found data for blocks that had none at or above the base */
	private int wantedBaseLevel;

	/** this frame: finest level used by any fill task */
	private int finestUsedLevel;

	/**
	 * @param multiResolutionStack single-channel, multi-resolution source
	 * @param viewportWidth width of the surface to be rendered
	 * @param pv {@code projection * view} matrix, transforms world coordinates to NDC coordinates
	 */
	public void init(
			final MultiResolutionStack3D< ? > multiResolutionStack,
			final TextureCache textureCache,
			final int viewportWidth,
			final Matrix4fc pv)
	{
		this.multiResolutionStack = multiResolutionStack;
		this.textureCache = textureCache;
		this.cacheSpec = textureCache.spec();

		final Matrix4f model = MatrixMath.affine( multiResolutionStack.getSourceTransform(), new Matrix4f() );
		pvm.set( pv ).mul( model );
		sizes.init( pvm, viewportWidth, multiResolutionStack.resolutions() );
		final int previousBaseLevel = baseLevel;
		final int previousViewBaseLevel = viewBaseLevel;
		viewBaseLevel = sizes.getBaseLevel();
		baseRaisedByRenderer = false;
		final boolean sameStack = previousStack != null && previousStack.equals( multiResolutionStack );
		if ( !sameStack )
		{
			finerBaseOffset = 0;
			overflowLimitFrames = 0;
		}
		if ( overflowLimitFrames > 0 && --overflowLimitFrames == 0 )
			overflowOffsetLimit = Integer.MAX_VALUE;
		previousStack = multiResolutionStack;
		final LevelFallbackOrder customOrder = levelFallbackOrder( multiResolutionStack.resolutions().get( 0 ) );
		// partial tiles without an order of their own: BVV's default order, but with the
		// "complete tiles first" choice below, so partial tiles never replace complete ones
		final LevelFallbackOrder order = customOrder != null ? customOrder
				: allowsPartialUpload( multiResolutionStack.resolutions().get( 0 ) ) ? LevelFallbackOrder::coarserOnly : null;
		finerFallback = order != null;
		if ( finerFallback )
		{
			final int numLevels = multiResolutionStack.resolutions().size();
			if ( levelOrder == null || levelOrder.length != numLevels )
				levelOrder = new int[ numLevels ][];
			for ( int best = 0; best < numLevels; ++best )
				levelOrder[ best ] = order.levelsToTry( best, numLevels );

			// Zoomed out since the previous frame (the view's base level rose): keep the previous (finer) base level for now, so that
			// complete finer tiles stay addressable until the coarser ones are complete; the usual
			// adaptation raises it afterwards. Only as far as a LUT of the whole volume would fit.
			if ( sameStack && viewBaseLevel > previousViewBaseLevel && viewBaseLevel > previousBaseLevel && listsFinerLevels( viewBaseLevel ) )
			{
				int hold = Math.min( viewBaseLevel - previousBaseLevel, Math.min( Math.min( MAX_FINER_LEVELS, viewBaseLevel ), overflowOffsetLimit ) );
				while ( hold > finerBaseOffset && !wholeVolumeLutFits( viewBaseLevel - hold ) )
					--hold;
				finerBaseOffset = Math.max( finerBaseOffset, hold );
			}
		}
		baseLevel = finerFallback ? Math.max( 0, viewBaseLevel - finerBaseOffset ) : viewBaseLevel;
	}

	/**
	 * Get the base resolution level for rendering the volume.
	 * Every block in the volumes LUT is at this level or higher (coarser).
	 * <p>
	 * This is chosen automatically, when calling {@link #init(MultiResolutionStack3D, TextureCache, int, Matrix4fc)}.
	 * It can be manually adjusted using {@link #setBaseLevel(int)}.
	 */
	public int getBaseLevel()
	{
		return baseLevel;
	}

	/**
	 * Set the base resolution level for rendering the volume.
	 * Every block in the volumes LUT is at this level or higher (coarser).
	 */
	/**
	 * Set the LUT size limits used when lowering the base level for finer fallback.
	 *
	 * @param maxDimension
	 *            maximum LUT width and height (GL_MAX_3D_TEXTURE_SIZE)
	 * @param maxDepth
	 *            maximum LUT depth for this volume (its share of GL_MAX_3D_TEXTURE_SIZE)
	 */
	public void setLutLimits( final int maxDimension, final int maxDepth )
	{
		lutMaxDimension = maxDimension;
		lutMaxDepth = maxDepth;
	}

	public void setBaseLevel( final int baseLevel )
	{
		if ( finerFallback && baseLevel > this.baseLevel )
		{
			// raised by the renderer because there are too many tiles: do not lower it again
			baseRaisedByRenderer = true;
			finerBaseOffset = Math.max( 0, viewBaseLevel - baseLevel );
			overflowOffsetLimit = finerBaseOffset;
			overflowLimitFrames = OVERFLOW_COOLDOWN_FRAMES;
		}
		this.baseLevel = baseLevel;
	}

	/**
	 * Get the size of a voxel at base resolution in world coordinates.
	 * Take a source voxel (0,0,0)-(1,1,1) at the
	 * base mipmap level and transform it to world coordinates.
	 * Take the minimum of the transformed voxels edge lengths.
	 */
	public double getBaseLevelVoxelSizeInWorldCoordinates()
	{
		final AffineTransform3D sourceToWorld = multiResolutionStack.getSourceTransform();
		final int[] r = multiResolutionStack.resolutions().get( baseLevel ).getR();

		final double[] tzero = new double[ 3 ];
		sourceToWorld.apply( new double[ 3 ], tzero );

		final double[] one = new double[ 3 ];
		final double[] tone = new double[ 3 ];
		double voxelSize = Double.POSITIVE_INFINITY;
		for ( int i = 0; i < 3; ++i )
		{
			for ( int d = 0; d < 3; ++d )
				one[ d ] = d == i ? r[ d ] : 0;
			sourceToWorld.apply( one, tone );
			LinAlgHelpers.subtract( tone, tzero, tone );
			voxelSize = Math.min( voxelSize, LinAlgHelpers.length( tone ) );
		}
		return voxelSize;
	}

	/**
	 * Sets up {@code RequiredBlocks} (internally) and creates a list of {@code FillTask}s for the cache to process.
	 *
	 * @return list of {@code FillTask}s
	 */
	public List< FillTask > getFillTasks()
	{
		// block coordinates are grid coordinates of baseLevel resolution
		requiredBlocks = getRequiredBlocks( baseLevel );
		assignBestLevels( requiredBlocks, baseLevel, baseLevel );
		wantedBaseLevel = baseLevel;
		finestUsedLevel = Integer.MAX_VALUE;
		final List< FillTask > fillTasks = getFillTasks( requiredBlocks, baseLevel );
		if ( finerFallback )
			updateFinerBaseOffset();
		return fillTasks;
	}

	/**
	 * @return whether every required block was completely available at the desired resolution level.
	 * I.e., if {@code false} is returned, the frame should be repainted until the remaining incomplete blocks are loaded.
	 */
	public boolean makeLut( final int timestamp )
	{
		final int[] rmin = requiredBlocks.getMin();
		final int[] rmax = requiredBlocks.getMax();
		lut.init( rmin, rmax, baseLevel );

		boolean complete = true;
		final int stackMaxLevel = multiResolutionStack.resolutions().size() - 1;
		// Cap max level so it stays within lutBlockScales / blockScales[] array bounds
		final int maxLevel = Math.min( stackMaxLevel, baseLevel + MultiVolumeShaderMip.NUM_BLOCK_SCALES - 2 );
		//final int maxLevel = multiResolutionStack.resolutions().size() - 1;
		final int[] r = multiResolutionStack.resolutions().get( baseLevel ).getR();
		final int[] gj = new int[ 3 ];
		for ( RequiredBlock block : requiredBlocks.getBlocks() )
		{
			final int[] g0 = block.getGridPos();
			if ( finerFallback )
			{
				complete &= putFirstPresentTile( block, g0, r, gj, maxLevel, timestamp );
				continue;
			}
			boolean placed = false;
			for ( int level = block.getBestLevel(); level <= maxLevel; ++level )
			{
				final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
				final double[] sj = resolution.getS();
				for ( int d = 0; d < 3; ++d )
					gj[ d ] = ( int ) ( g0[ d ] * sj[ d ] * r[ d ] );
				final TextureCache.Tile tile = textureCache.get( new ImageBlockKey<>( resolution, gj ) );
				if ( tile != null )
				{
					tile.useAtTimestamp( timestamp );
					lut.putTile( g0, tile, level );
					if ( level != block.getBestLevel() || tile.state() == TextureCache.ContentState.INCOMPLETE )
						complete = false;
					placed = true;
					break;
				}
				else if ( level == maxLevel )
					complete = false;
			}
		}
		return complete;
	}

	/**
	 * Set up {@code lutBlockScales} array for shader.
	 * <ul>
	 * <li>{@code lutBlockScales[0] = (0,0,0)} is used for oob blocks.</li>
	 * <li>{@code lutBlockScales[i+1]} is the relative scale between {@code baseLevel} and level {@code baseLevel+i}</li>
	 * <li>{@code lutBlockScales[i+1] = (0,0,0)} for {@code i > maxLevel} is used to fill up the array to {@code NUM_BLOCK_SCALES}</li>
	 * </ul>
	 *
	 * @param NUM_BLOCK_SCALES
	 * @return
	 */
	public float[][] getLutBlockScales( final int NUM_BLOCK_SCALES )
	{
		final float[][] lutBlockScales = new float[ NUM_BLOCK_SCALES ][ 3 ];

		final int[] r = multiResolutionStack.resolutions().get( baseLevel ).getR();
		for ( int d = 0; d < 3; ++d )
			lutBlockScales[ 0 ][ d ] = 0;

		final int stackMaxLevel = multiResolutionStack.resolutions().size() - 1;
		//final int maxLevel = multiResolutionStack.resolutions().size() - 1;
		// Cap max level to available array slots (NUM_BLOCK_SCALES - 1)
		final int maxLevel = Math.min( stackMaxLevel, baseLevel + NUM_BLOCK_SCALES - 2 );
		for ( int level = baseLevel; level <= maxLevel; ++level )
		{
			final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
			final double[] sj = resolution.getS();
			final int i = 1 + level - baseLevel;
			for ( int d = 0; d < 3; ++d )
				lutBlockScales[ i ][ d ] = ( float ) ( sj[ d ] * r[ d ] );
		}

		return lutBlockScales;
	}

	// TODO: revise / remove
	public Matrix4f getIms()
	{
		return MatrixMath.affine( multiResolutionStack.getSourceTransform(), new Matrix4f() ).mul( getUpscale( baseLevel ) ).invert();
	}

	// TODO: revise / remove
	public Vector3f getSourceLevelMin()
	{
		final Interval lbb = multiResolutionStack.resolutions().get( baseLevel ).getImage();
		final Vector3f sourceLevelMin = new Vector3f( lbb.min( 0 ) - 0.5f, lbb.min( 1 ) - 0.5f, lbb.min( 2 ) - 0.5f );
		return sourceLevelMin;
	}

	// TODO: revise / remove
	public Vector3f getSourceLevelMax()
	{
		final Interval lbb = multiResolutionStack.resolutions().get( baseLevel ).getImage();
		final Vector3f sourceLevelMax = new Vector3f( lbb.max( 0 ) + 0.5f, lbb.max( 1 ) + 0.5f, lbb.max( 2 ) + 0.5f );
		return sourceLevelMax;
	}

	public LookupTextureARGB getLookupTexture()
	{
		return lut;
	}

	public TextureCache getTextureCache()
	{
		return textureCache;
	}




	/**
	 * Get visible blocks in grid coordinates of {@code baseLevel} resolution.
	 */
	private RequiredBlocks getRequiredBlocks( final int baseLevel )
	{
		final Matrix4fc pvms = pvm.mul( getUpscale( baseLevel ), new Matrix4f() );
		final long[] gridMin = new long[ 3 ];
		final long[] gridMax = new long[ 3 ];
		getGridMinMax( baseLevel, gridMin, gridMax );
		return FindRequiredBlocks.getRequiredLevelBlocksFrustum( pvms, cacheSpec.blockSize(), gridMin, gridMax );
	}

	/**
	 * Determine best resolution level for each block.
	 * Block coordinates are grid coordinates of {@code baseLevel} resolution
	 * Best resolution is capped at {@code minLevel}.
	 * ({@code minLevel <= bestLevel})
	 */
	private void assignBestLevels( final RequiredBlocks requiredBlocks, final int baseLevel, final int minLevel )
	{
		final int[] r = multiResolutionStack.resolutions().get( baseLevel ).getR();
		final int[] blockSize = cacheSpec.blockSize();
		final int[] scale = new int[] {
				blockSize[ 0 ] * r[ 0 ],
				blockSize[ 1 ] * r[ 1 ],
				blockSize[ 2 ] * r[ 2 ]
		};
		final Vector3f blockCenter = new Vector3f();
		final Vector3f tmp = new Vector3f();
		for ( final RequiredBlock block : requiredBlocks.getBlocks() )
		{
			final int[] g0 = block.getGridPos();
			blockCenter.set(
					( g0[ 0 ] + 0.5f ) * scale[ 0 ],
					( g0[ 1 ] + 0.5f ) * scale[ 1 ],
					( g0[ 2 ] + 0.5f ) * scale[ 2 ] );
			int bestLevel = Math.max( minLevel, sizes.bestLevel( blockCenter, tmp ) );
			if ( finerFallback )
				bestLevel = Math.min( bestLevel, Math.min( multiResolutionStack.resolutions().size() - 1, baseLevel + MultiVolumeShaderMip.NUM_BLOCK_SCALES - 2 ) );
			block.setBestLevel( bestLevel );
		}
	}

	private List< FillTask > getFillTasks( final RequiredBlocks requiredBlocks, final int baseLevel )
	{
		if ( finerFallback )
			return getFillTasksWithFinerFallback( requiredBlocks, baseLevel );
		final int maxLevel = multiResolutionStack.resolutions().size() - 1;
		final int[] r = multiResolutionStack.resolutions().get( baseLevel ).getR();
		final HashSet< ImageBlockKey< ? > > existingKeys = new HashSet<>();
		final List< FillTask > fillTasks = new ArrayList<>();
		final int[] gj = new int[ 3 ];
		for ( RequiredBlock block : requiredBlocks.getBlocks() )
		{
			final int[] g0 = block.getGridPos();
			for ( int level = block.getBestLevel(); level <= maxLevel; ++level )
			{
				final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
				final double[] sj = resolution.getS();
				for ( int d = 0; d < 3; ++d )
					gj[ d ] = ( int ) ( g0[ d ] * sj[ d ] * r[ d ] );

				final ImageBlockKey< ResolutionLevel3D< ? > > key = new ImageBlockKey<>( resolution, gj );
				if ( !existingKeys.contains( key ) )
				{
					existingKeys.add( key );
					final TextureCache.Tile tile = textureCache.get( key );
					if ( tile != null || canLoadCompletely( key ) || level == maxLevel )
					{
						fillTasks.add( new DefaultFillTask( key, buf -> loadTile( key, buf ), () -> containsData( key ), () -> countLoadedCells( key ) ) );
						break;
					}
				}
				else
					break; // TODO: is this always ok?
			}
		}

		return fillTasks;
	}

	/**
	 * Fill tasks for stacks with a {@link LevelFallbackOrder}: the levels of the block's list are
	 * tried in order (those the LUT can address, from {@link #baseLevel} up). For blocks that have
	 * nothing at or above the base level, finer levels below it are probed (once per
	 * best-level tile), and {@link #wantedBaseLevel} records the finest level with data,
	 * so that the base level can be lowered for the next frame.
	 */
	private List< FillTask > getFillTasksWithFinerFallback( final RequiredBlocks requiredBlocks, final int baseLevel )
	{
		final int maxLevel = Math.min( multiResolutionStack.resolutions().size() - 1, baseLevel + MultiVolumeShaderMip.NUM_BLOCK_SCALES - 2 );
		final int lowestProbeLevel = Math.max( 0, viewBaseLevel - Math.min( MAX_FINER_LEVELS, viewBaseLevel ) );
		final int[] r = multiResolutionStack.resolutions().get( baseLevel ).getR();
		// key -> whether complete / partially available; each key is checked once per frame
		final HashMap< ImageBlockKey< ? >, Boolean > completeSeen = new HashMap<>();
		final HashMap< ImageBlockKey< ? >, Boolean > partialSeen = new HashMap<>();
		final HashSet< ImageBlockKey< ? > > taskKeys = new HashSet<>();
		final HashSet< ImageBlockKey< ? > > probed = new HashSet<>();
		final List< FillTask > fillTasks = new ArrayList<>();
		for ( RequiredBlock block : requiredBlocks.getBlocks() )
		{
			final int[] g0 = block.getGridPos();
			final int best = block.getBestLevel();
			final int[] order = levelOrder[ best ];
			boolean listsLevelsBelowBase = false;

			// 1) the first level in the list that is complete (in the texture cache, or all cells loaded).
			//    Requests the cells of every level it passes, the best level first.
			boolean foundComplete = false;
			for ( final int level : order )
			{
				if ( level < baseLevel )
					listsLevelsBelowBase = true;
				else if ( level <= maxLevel && tryComplete( keyAt( level, g0, r ), level, completeSeen, taskKeys, fillTasks ) )
				{
					foundComplete = true;
					break;
				}
			}

			// 2) nothing complete: the first level that is partially there (data still arriving)
			boolean found = foundComplete;
			if ( !found )
				for ( final int level : order )
					if ( level >= baseLevel && level <= maxLevel && tryPartial( keyAt( level, g0, r ), level, partialSeen, taskKeys, fillTasks ) )
					{
						found = true;
						break;
					}

			// 3) nothing complete at the levels the LUT can address: is there something at listed levels finer
			//    than the base level? then lower the base next frame. Complete tiles already on the GPU first
			//    (e.g. after zooming out: keep them until the coarser tile is complete; requests nothing),
			//    then, if nothing at all was found, data that is partially there (live data).
			if ( !foundComplete && listsLevelsBelowBase && baseLevel > lowestProbeLevel && probed.add( keyAt( best, g0, r ) ) )
			{
				int wanted = Integer.MAX_VALUE;
				for ( final int level : order )
					if ( level < baseLevel && level >= lowestProbeLevel && hasCompleteTilesUnder( level, g0, r ) )
					{
						wanted = level;
						break;
					}
				if ( wanted == Integer.MAX_VALUE && !found )
					for ( final int level : order )
						if ( level < baseLevel && level >= lowestProbeLevel && hasDataUnder( level, g0, r ) )
						{
							wanted = level;
							break;
						}
				if ( wanted != Integer.MAX_VALUE )
					wantedBaseLevel = Math.min( wantedBaseLevel, wanted );
			}
		}
		return fillTasks;
	}

	/**
	 * Make a fill task for {@code key} if its tile is in the texture cache and COMPLETE, or all its
	 * cells are loaded (then it will be uploaded completely). Always calls {@code canLoadCompletely},
	 * which requests (queues) the cells of the block.
	 *
	 * @return whether the block is complete at this level
	 */
	private boolean tryComplete( final ImageBlockKey< ResolutionLevel3D< ? > > key, final int level,
			final HashMap< ImageBlockKey< ? >, Boolean > seen, final HashSet< ImageBlockKey< ? > > taskKeys, final List< FillTask > fillTasks )
	{
		final Boolean known = seen.get( key );
		if ( known != null )
			return known;
		final TextureCache.Tile tile = textureCache.get( key );
		final boolean loadable = canLoadCompletely( key );
		final boolean complete = loadable || ( tile != null && tile.state() == TextureCache.ContentState.COMPLETE );
		seen.put( key, complete );
		if ( complete )
			addTask( key, level, taskKeys, fillTasks );
		return complete;
	}

	/**
	 * Make a fill task for {@code key} if its tile is in the texture cache (in any state) or
	 * some cell under its core is loaded: a partial tile, uploaded with zeros for missing cells.
	 *
	 * @return whether the block is partially available at this level
	 */
	private boolean tryPartial( final ImageBlockKey< ResolutionLevel3D< ? > > key, final int level,
			final HashMap< ImageBlockKey< ? >, Boolean > seen, final HashSet< ImageBlockKey< ? > > taskKeys, final List< FillTask > fillTasks )
	{
		final Boolean known = seen.get( key );
		if ( known != null )
			return known;
		final boolean available = textureCache.get( key ) != null || canLoadPartially( key );
		seen.put( key, available );
		if ( available )
			addTask( key, level, taskKeys, fillTasks );
		return available;
	}

	private void addTask( final ImageBlockKey< ResolutionLevel3D< ? > > key, final int level, final HashSet< ImageBlockKey< ? > > taskKeys, final List< FillTask > fillTasks )
	{
		if ( taskKeys.add( key ) )
			fillTasks.add( new DefaultFillTask( key, buf -> loadTile( key, buf ), () -> containsData( key ), () -> countLoadedCells( key ) ) );
		finestUsedLevel = Math.min( finestUsedLevel, level );
	}

	/**
	 * Whether any block at the finer {@code level} inside base-level block {@code g0} is in the
	 * texture cache and COMPLETE. Looks only at the GPU cache: requests nothing.
	 */
	private boolean hasCompleteTilesUnder( final int level, final int[] g0, final int[] baseR )
	{
		final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
		final int[] rl = resolution.getR();
		final int[] blockSize = cacheSpec.blockSize();
		final int[] start = new int[ 3 ];
		final int[] end = new int[ 3 ];
		for ( int d = 0; d < 3; ++d )
		{
			final int n = Math.max( 1, baseR[ d ] / rl[ d ] );
			final int numBlocks = ( int ) ( ( resolution.getImage().dimension( d ) + blockSize[ d ] - 1 ) / blockSize[ d ] );
			start[ d ] = g0[ d ] * n;
			end[ d ] = Math.min( start[ d ] + n, numBlocks );
		}
		for ( int z = start[ 2 ]; z < end[ 2 ]; ++z )
			for ( int y = start[ 1 ]; y < end[ 1 ]; ++y )
				for ( int x = start[ 0 ]; x < end[ 0 ]; ++x )
				{
					final TextureCache.Tile tile = textureCache.get( new ImageBlockKey<>( resolution, new int[] { x, y, z } ) );
					if ( tile != null && tile.state() == TextureCache.ContentState.COMPLETE )
						return true;
				}
		return false;
	}

	/**
	 * Whether any block at the finer {@code level} inside base-level block {@code g0} is present
	 * in the texture cache or has loaded cells. Checks all of them (e.g. 2x2x2 one level down),
	 * stopping at the first one with data, so a missing first sub-block does not hide the others.
	 * Requesting them also queues their cells for loading.
	 */
	private boolean hasDataUnder( final int level, final int[] g0, final int[] baseR )
	{
		final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
		final int[] rl = resolution.getR();
		final int[] blockSize = cacheSpec.blockSize();
		final int[] start = new int[ 3 ];
		final int[] end = new int[ 3 ];
		for ( int d = 0; d < 3; ++d )
		{
			final int n = Math.max( 1, baseR[ d ] / rl[ d ] );
			final int numBlocks = ( int ) ( ( resolution.getImage().dimension( d ) + blockSize[ d ] - 1 ) / blockSize[ d ] );
			start[ d ] = g0[ d ] * n;
			end[ d ] = Math.min( start[ d ] + n, numBlocks );
		}
		for ( int z = start[ 2 ]; z < end[ 2 ]; ++z )
			for ( int y = start[ 1 ]; y < end[ 1 ]; ++y )
				for ( int x = start[ 0 ]; x < end[ 0 ]; ++x )
				{
					final ImageBlockKey< ResolutionLevel3D< ? > > key = new ImageBlockKey<>( resolution, new int[] { x, y, z } );
					if ( textureCache.get( key ) != null || canLoadPartially( key ) )
						return true;
				}
		return false;
	}

	/** key of the block at {@code level} that contains base-level block {@code g0} */
	private ImageBlockKey< ResolutionLevel3D< ? > > keyAt( final int level, final int[] g0, final int[] baseR )
	{
		final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
		final double[] sj = resolution.getS();
		final int[] gj = new int[ 3 ];
		for ( int d = 0; d < 3; ++d )
			gj[ d ] = ( int ) ( g0[ d ] * sj[ d ] * baseR[ d ] );
		return new ImageBlockKey<>( resolution, gj );
	}

	/**
	 * Adapt {@link #finerBaseOffset} for the next frame: go down at once to the finest
	 * level that probing found data at; come back up one level per frame when the lowered
	 * levels are no longer used. Never lower it again in a frame where the renderer raised it.
	 */
	private void updateFinerBaseOffset()
	{
		final int cap = Math.min( Math.min( MAX_FINER_LEVELS, viewBaseLevel ), overflowOffsetLimit );
		final int used = finestUsedLevel == Integer.MAX_VALUE ? viewBaseLevel : Math.min( finestUsedLevel, viewBaseLevel );
		int target = viewBaseLevel - used;
		if ( wantedBaseLevel < baseLevel )
			target = Math.max( target, viewBaseLevel - wantedBaseLevel );
		target = Math.max( 0, Math.min( cap, target ) );
		if ( target > finerBaseOffset )
		{
			// lower only as far as the LUT stays within its limits
			while ( target > finerBaseOffset && !lutFits( viewBaseLevel - target ) )
				--target;
			if ( !baseRaisedByRenderer )
				finerBaseOffset = target;
		}
		else if ( target < finerBaseOffset )
			finerBaseOffset = finerBaseOffset - 1;

		// the current LUT has grown too large (e.g. after zooming out): step back up
		if ( finerBaseOffset > 0 && baseLevel < viewBaseLevel && !lutFits( baseLevel ) )
			finerBaseOffset = Math.min( finerBaseOffset, viewBaseLevel - baseLevel - 1 );
	}

	/** whether the level list for {@code bestLevel} contains levels finer than it */
	private boolean listsFinerLevels( final int bestLevel )
	{
		for ( final int level : levelOrder[ bestLevel ] )
			if ( level < bestLevel )
				return true;
		return false;
	}

	/**
	 * Whether a LUT covering the whole volume at {@code level} would stay within the LUT limits
	 * (an upper bound for any view, so it can be checked before the visible blocks are known).
	 */
	private boolean wholeVolumeLutFits( final int level )
	{
		final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
		final int[] blockSize = cacheSpec.blockSize();
		long texels = 1;
		for ( int d = 0; d < 3; ++d )
		{
			final long n = ( resolution.getImage().dimension( d ) + blockSize[ d ] - 1 ) / blockSize[ d ] + 2;
			if ( n > ( d == 2 ? lutMaxDepth : lutMaxDimension ) )
				return false;
			texels *= n;
		}
		return texels <= MAX_FALLBACK_LUT_TEXELS;
	}

	/**
	 * Estimate whether the LUT for the visible region would stay within its limits at
	 * {@code candidateBase}, from the block range required at the current base level.
	 * At the view's own base level only the texture size limits apply (as without fallback).
	 */
	private boolean lutFits( final int candidateBase )
	{
		if ( requiredBlocks == null || requiredBlocks.getBlocks().isEmpty() )
			return true;
		final int[] rmin = requiredBlocks.getMin();
		final int[] rmax = requiredBlocks.getMax();
		final int[] rCurrent = multiResolutionStack.resolutions().get( baseLevel ).getR();
		final int[] rCandidate = multiResolutionStack.resolutions().get( candidateBase ).getR();
		long texels = 1;
		for ( int d = 0; d < 3; ++d )
		{
			// + 2: LookupTextureARGB pads by one texel on each side
			final long n = ( long ) ( rmax[ d ] - rmin[ d ] + 1 ) * rCurrent[ d ] / rCandidate[ d ] + 2;
			if ( n > ( d == 2 ? lutMaxDepth : lutMaxDimension ) )
				return false;
			texels *= n;
		}
		return candidateBase >= viewBaseLevel || texels <= MAX_FALLBACK_LUT_TEXELS;
	}

	private boolean canLoadCompletely( final ImageBlockKey< ResolutionLevel3D< ? > > key )
	{
		return tileAccess.get( key.image(), cacheSpec ).canLoadCompletely( key.pos(), false );
	}

	/**
	 * For stacks using the ordered level choice: put the first level of the block's list whose tile is
	 * in the texture cache and COMPLETE into the LUT, or, if there is none, the first with a partial
	 * (INCOMPLETE) tile. Only levels the LUT can address are considered.
	 *
	 * @return whether the block is complete (its best level, completely loaded)
	 */
	private boolean putFirstPresentTile( final RequiredBlock block, final int[] g0, final int[] r, final int[] gj, final int maxLevel, final int timestamp )
	{
		final int best = block.getBestLevel();
		// first pass: COMPLETE tiles only; second pass: also INCOMPLETE (partial) tiles
		for ( int pass = 0; pass < 2; ++pass )
		{
			for ( final int level : levelOrder[ best ] )
			{
				if ( level < baseLevel || level > maxLevel )
					continue;
				final ResolutionLevel3D< ? > resolution = multiResolutionStack.resolutions().get( level );
				final double[] sj = resolution.getS();
				for ( int d = 0; d < 3; ++d )
					gj[ d ] = ( int ) ( g0[ d ] * sj[ d ] * r[ d ] );
				final TextureCache.Tile tile = textureCache.get( new ImageBlockKey<>( resolution, gj ) );
				if ( tile != null && ( pass == 1 || tile.state() == TextureCache.ContentState.COMPLETE ) )
				{
					tile.useAtTimestamp( timestamp );
					lut.putTile( g0, tile, level );
					return level == best && tile.state() == TextureCache.ContentState.COMPLETE;
				}
			}
		}
		return false;
	}

	/** the {@link LevelFallbackOrder} of a resolution level's image (unwrapping a VolatileView), or null */
	private static LevelFallbackOrder levelFallbackOrder( final ResolutionLevel3D< ? > resolution )
	{
		Object img = resolution.getImage();
		if ( img instanceof VolatileView )
			img = ( ( VolatileView< ?, ? > ) img ).getVolatileViewData().getImg();
		return img instanceof LevelFallbackOrder ? ( LevelFallbackOrder ) img : null;
	}

	/** images marked {@link PartialTileUpload} (e.g. data still being written) get partial tiles uploaded **/
	private static boolean allowsPartialUpload( final ImageBlockKey< ResolutionLevel3D< ? > > key )
	{
		return allowsPartialUpload( key.image() );
	}

	private static boolean allowsPartialUpload( final ResolutionLevel3D< ? > resolution )
	{
		Object img = resolution.getImage();
		if ( img instanceof VolatileView )
			img = ( ( VolatileView< ?, ? > ) img ).getVolatileViewData().getImg();
		return img instanceof PartialTileUpload;
	}

	/** whether some cell under the block's core is loaded; cells reaching only into the padding (neighbours) do not count */
	private boolean canLoadPartially( final ImageBlockKey< ResolutionLevel3D< ? > > key )
	{
		return tileAccess.get( key.image(), cacheSpec ).canLoadPartiallyCore( key.pos() );
	}

	private int countLoadedCells( final ImageBlockKey< ResolutionLevel3D< ? > > key )
	{
		return tileAccess.get( key.image(), cacheSpec ).countLoadedCells( key.pos() );
	}

	private boolean containsData( final ImageBlockKey< ResolutionLevel3D< ? > > key )
	{
		if ( allowsPartialUpload( key ) )
			return canLoadPartially( key );
		/*
		 * TODO.
		 *
		 * ContainsData is called to determine whether it makes sense to upload a partially completed block.
		 *
		 * Using TileAccess.canLoadCompletely will not upload any partial block, saving on texture upload bandwidth.
		 *
		 * Using TileAccess.canLoadPartially will upload any partial blocks, consuming (typically much) more texture upload bandwidth,
		 * but potentially presenting a more complete volume to the user.
		 *
		 * Decisions, decisions...
		 */
		return tileAccess.get( key.image(), cacheSpec ).canLoadCompletely( key.pos(), true );
//		return tileAccess.get( key.image(), cacheSpec ).canLoadPartially( key.pos() );
	}

	private boolean loadTile( final ImageBlockKey< ResolutionLevel3D< ? > > key, final UploadBuffer buffer )
	{
		return tileAccess.get( key.image(), cacheSpec ).loadTile( key.pos(), buffer );
	}

	/**
	 * Compute intersection of view frustum and source bounding box in grid coordinates of the specified resolutions {@code level}.
	 *
	 * @param level
	 * 		resolution level
	 */
	private void getGridMinMax( int level, long[] gridMin, long[] gridMax )
	{
		final Matrix4fc ipvms = pvm.mul( getUpscale( level ), new Matrix4f() ).invert();

		final Interval lbb = multiResolutionStack.resolutions().get( level ).getImage();
		final Vector3f fbbmin = new Vector3f();
		final Vector3f fbbmax = new Vector3f();
		ipvms.frustumAabb( fbbmin, fbbmax );
		for ( int d = 0; d < 3; ++d )
		{
			final float lbbmin = lbb.min( d ); // TODO -0.5 offset?
			final float lbbmax = lbb.max( d ); // TODO -0.5 offset?
			gridMin[ d ] = ( long ) ( Math.max( fbbmin.get( d ), lbbmin ) / cacheSpec.blockSize()[ d ] );
			gridMax[ d ] = ( long ) ( Math.min( fbbmax.get( d ), lbbmax ) / cacheSpec.blockSize()[ d ] );
		}
	}

	private Matrix4f getUpscale( int level )
	{
		return getUpscale( level, new Matrix4f() );
	}

	private Matrix4f getUpscale( int level, Matrix4f dest )
	{
		final int[] r = multiResolutionStack.resolutions().get( level ).getR();
		final int bsx = r[ 0 ];
		final int bsy = r[ 1 ];
		final int bsz = r[ 2 ];
		return dest.set(
				bsx, 0, 0, 0,
				0, bsy, 0, 0,
				0, 0, bsz, 0,
				0.5f * ( bsx - 1 ), 0.5f * ( bsy - 1 ), 0.5f * ( bsz - 1 ), 1 );
	}
}
