package io.github.pfwikis.tile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import io.github.pfwikis.util.Jackson;

/**
 * Splits a finished PMTiles archive into numbered files small enough to be
 * cached by Cloudflare. The frontend receives the resulting file names and
 * sizes through a generated TypeScript file and presents the chunks as one
 * logical archive.
 */
public final class PmtilesSplitter {
	public static final long DEFAULT_CHUNK_SIZE = Long.getLong("tile.pmtilesChunkSize", 265L * 1024 * 1024);

	private static final int BUFFER_SIZE = 1 << 20;
	private static final String EXTENSION = ".pmtiles";

	private PmtilesSplitter() {}

	public record SplitResult(String archive, List<String> chunks, List<Long> sizes, long totalLength) {}

	/**
	 * Replaces {@code archive} with {@code archiveBase-0.pmtiles},
	 * {@code archiveBase-1.pmtiles}, ... Archives that fit in one chunk still
	 * become chunk 0, so the generated metadata is uniform. Stale chunks from an
	 * earlier build are removed.
	 */
	public static SplitResult split(Path archive) throws IOException {
		return split(archive, DEFAULT_CHUNK_SIZE);
	}

	public static SplitResult split(Path archive, long chunkSize) throws IOException {
		if(chunkSize <= 0)
			throw new IllegalArgumentException("chunkSize must be positive");
		if(!Files.isRegularFile(archive))
			throw new IOException("PMTiles archive does not exist: " + archive);

		var fileName = archive.getFileName().toString();
		var baseName = baseName(fileName);
		var dir = archive.toAbsolutePath().getParent();
		deleteStaleChunks(dir, baseName);

		long totalLength = Files.size(archive);
		if(totalLength == 0)
			throw new IOException("PMTiles archive is empty: " + archive);
		if(dir == null)
			throw new IOException("Unable to resolve directory of " + archive);

		var chunks = new ArrayList<String>();
		var sizes = new ArrayList<Long>();
		var created = new ArrayList<Path>();
		var buffer = new byte[BUFFER_SIZE];
		long position = 0;
		try(var in = Files.newInputStream(archive)) {
			while(position < totalLength) {
				var name = baseName + "-" + chunks.size() + EXTENSION;
				var chunkPath = dir.resolve(name);
				long chunkLength = 0;
				try(var out = Files.newOutputStream(chunkPath,
					StandardOpenOption.CREATE,
					StandardOpenOption.WRITE,
					StandardOpenOption.TRUNCATE_EXISTING
				)) {
					while(chunkLength < chunkSize && position < totalLength) {
						int wanted = (int)Math.min(buffer.length,
							Math.min(chunkSize - chunkLength, totalLength - position));
						int read = in.read(buffer, 0, wanted);
						if(read < 0)
							throw new IOException("PMTiles archive was truncated while splitting: " + archive);
						out.write(buffer, 0, read);
						position += read;
						chunkLength += read;
					}
				}
				created.add(chunkPath);
				chunks.add(name);
				sizes.add(chunkLength);
			}
			Files.delete(archive);
			return new SplitResult(fileName, List.copyOf(chunks), List.copyOf(sizes), totalLength);
		} catch(IOException | RuntimeException e) {
			for(Path chunkPath : created) {
				try {
					Files.deleteIfExists(chunkPath);
				} catch(IOException cleanupFailure) {
					e.addSuppressed(cleanupFailure);
				}
			}
			throw e;
		}
	}

	/** Writes the split layout as TypeScript constants consumed at frontend build time. */
	public static void writeTypescriptMetadata(Path file, SplitResult result) throws IOException {
		var parent = file.toAbsolutePath().getParent();
		if(parent != null)
			Files.createDirectories(parent);
		var content = new StringBuilder()
			.append("export const pmtilesChunks = ")
			.append(Jackson.JSON.writeValueAsString(result.chunks()))
			.append(" as const;\n")
			.append("export const pmtilesChunkSizes = ")
			.append(Jackson.JSON.writeValueAsString(result.sizes()))
			.append(" as const;\n")
			.append("export const pmtilesTotalLength = ")
			.append(result.totalLength())
			.append(";\n")
			.toString();
		Files.writeString(file, content);
	}

	private static String baseName(String fileName) {
		return fileName.endsWith(EXTENSION) && fileName.length() > EXTENSION.length()
			? fileName.substring(0, fileName.length() - EXTENSION.length())
			: fileName;
	}

	private static void deleteStaleChunks(Path dir, String baseName) throws IOException {
		if(dir == null || !Files.isDirectory(dir))
			return;
		var stale = Pattern.compile(Pattern.quote(baseName) + "-\\d+" + Pattern.quote(EXTENSION));
		try(var paths = Files.list(dir)) {
			for(Path path : paths.toList()) {
				if(stale.matcher(path.getFileName().toString()).matches())
					Files.deleteIfExists(path);
			}
		}
	}
}
