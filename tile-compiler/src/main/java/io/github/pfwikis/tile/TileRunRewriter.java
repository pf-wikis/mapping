package io.github.pfwikis.tile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Replays cached tile run files in a new process. The files reference the
 * process-global layer and attribute dictionary ids of the run that produced
 * them, so they are rewritten in one streaming pass: each cached attribute map
 * is re-interned in the live {@link TileContext} and the ids in the files are
 * remapped. Everything else, especially the per-layer {@code order} that drives
 * draw order, is copied verbatim.
 */
final class TileRunRewriter {

	private TileRunRewriter() {}

	/** The layer's interned attribute maps, in ascending id order. */
	static List<TileLayerRunCache.AttrsEntry> exportAttrs(String layerName, TileContext context) {
		var result = new ArrayList<TileLayerRunCache.AttrsEntry>();
		for(var id : context.seenAttrIdsFor(layerName))
			result.add(new TileLayerRunCache.AttrsEntry(id, context.attrs(id)));
		return result;
	}

	/**
	 * Rewrites the cached files into {@code targetDir} with the live context's
	 * ids and repopulates the layer's fields metadata.
	 */
	static TileLayerRunCache.LoadedRuns materialize(
		TileLayerRunCache.CachedLayer cached,
		String layerName,
		int newLayerId,
		TileContext context,
		Path targetDir
	) throws IOException {
		Files.createDirectories(targetDir);

		int maxOldId = -1;
		for(var entry : cached.attrs())
			maxOldId = Math.max(maxOldId, entry.id());
		int[] attrsRemap = new int[maxOldId + 1];
		for(var entry : cached.attrs()) {
			int newId = context.attrsId(entry.attrs());
			attrsRemap[entry.id()] = newId;
			context.addFields(layerName, newId, entry.attrs());
		}

		var runs = new ArrayList<Path>(cached.runs().size());
		for(int i=0;i<cached.runs().size();i++)
			runs.add(rewriteRun(cached.runs().get(i), targetDir.resolve("run-"+i+".bin"),
				cached.layerId(), newLayerId, attrsRemap));
		var fillRuns = new ArrayList<Path>(cached.fillRuns().size());
		for(int i=0;i<cached.fillRuns().size();i++)
			fillRuns.add(rewriteFill(cached.fillRuns().get(i), targetDir.resolve("fill-"+i+".bin"),
				cached.layerId(), newLayerId, attrsRemap));
		return new TileLayerRunCache.LoadedRuns(runs, fillRuns);
	}

	private static Path rewriteRun(Path from, Path to, int oldLayerId, int newLayerId, int[] attrsRemap)
		throws IOException {
		try(var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(from), 1 << 20));
			var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(to), 1 << 20))) {
			while(true) {
				long tileId;
				try {
					tileId = in.readLong();
				} catch(EOFException e) {
					break;
				}
				out.writeLong(tileId);
				int count = TileStore.readVarInt(in);
				TileStore.writeVarInt(out, count);
				for(int i=0;i<count;i++) {
					int layer = TileStore.readVarInt(in);
					if(layer != oldLayerId)
						throw new IOException("Layer id mismatch in "+from+": "+layer+" != "+oldLayerId);
					int attrs = TileStore.readVarInt(in);
					if(attrs < 0 || attrs >= attrsRemap.length)
						throw new IOException("Unknown attrs id "+attrs+" in "+from);
					long order = TileStore.readVarLong(in);
					int type = in.readUnsignedByte();
					boolean fill = in.readBoolean();

					TileStore.writeVarInt(out, newLayerId);
					TileStore.writeVarInt(out, attrsRemap[attrs]);
					TileStore.writeVarLong(out, order);
					out.write(type);
					out.writeBoolean(fill);
					copyCommands(in, out);
				}
			}
		}
		return to;
	}

	private static Path rewriteFill(Path from, Path to, int oldLayerId, int newLayerId, int[] attrsRemap)
		throws IOException {
		try(var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(from), 1 << 20));
			var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(to), 1 << 20))) {
			int layer = TileStore.readVarInt(in);
			if(layer != oldLayerId)
				throw new IOException("Layer id mismatch in "+from+": "+layer+" != "+oldLayerId);
			long order = TileStore.readVarLong(in);
			int attrs = TileStore.readVarInt(in);
			if(attrs < 0 || attrs >= attrsRemap.length)
				throw new IOException("Unknown attrs id "+attrs+" in "+from);
			int type = in.readUnsignedByte();

			TileStore.writeVarInt(out, newLayerId);
			TileStore.writeVarLong(out, order);
			TileStore.writeVarInt(out, attrsRemap[attrs]);
			out.write(type);
			copyCommands(in, out);
			int numRuns = TileStore.readVarInt(in);
			TileStore.writeVarInt(out, numRuns);
			for(int i=0;i<numRuns;i++) {
				TileStore.writeVarLong(out, TileStore.readVarLong(in));
				TileStore.writeVarLong(out, TileStore.readVarLong(in));
			}
		}
		return to;
	}

	private static void copyCommands(DataInputStream in, DataOutputStream out) throws IOException {
		int length = TileStore.readVarInt(in);
		TileStore.writeVarInt(out, length);
		for(int i=0;i<length;i++)
			TileStore.writeVarInt(out, TileStore.readVarInt(in));
	}
}
