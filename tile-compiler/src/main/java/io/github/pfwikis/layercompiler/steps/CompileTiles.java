package io.github.pfwikis.layercompiler.steps;

import java.io.File;
import java.nio.file.Files;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.DoubleUnaryOperator;

import io.github.pfwikis.layercompiler.cache.CacheManager;
import io.github.pfwikis.layercompiler.cache.TileRunCache;
import io.github.pfwikis.layercompiler.description.Ctx;
import io.github.pfwikis.layercompiler.description.StepDescription;
import io.github.pfwikis.layercompiler.steps.model.Inputs;
import io.github.pfwikis.layercompiler.steps.model.StepExecutor;
import io.github.pfwikis.layercompiler.steps.model.Time;
import io.github.pfwikis.layercompiler.steps.model.content.Content;
import io.github.pfwikis.layercompiler.steps.model.data.GeoData;
import io.github.pfwikis.model.FeatureCollection;
import io.github.pfwikis.model.Geometry;
import io.github.pfwikis.model.LngLat;
import io.github.pfwikis.tile.MltPmtilesCompiler;
import io.github.pfwikis.tile.PmtilesSplitter;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Getter @Setter
@Time.Requirement(Time.Requirement.Value.REQUIRES_MERGED)
public class CompileTiles extends StepExecutor {

	private String filename = "golarion";
	private String extension = "pmtiles";

	@Override
	public boolean isCacheable() {
		// All output is written as side-effect files (PMTiles, gen metadata); the
		// per-layer tile-run cache in process() handles caching instead.
		return false;
	}

    @Override
    public Content process(Inputs in) throws Exception {
    	log.info("Compiling Tiles");

    	var meta = in.getInput("time-meta").toFeatureCollection().getProperties().getTimeMeta();
    	Objects.requireNonNull(meta);

    	int maxZoom = Ctx.INSTANCE.getOptions().getMaxZoom();
    	var cacheEnabled = CacheManager.INSTANCE.isEnabled();
    	var runCache = cacheEnabled ? new TileRunCache() : null;
    	var layers = new LinkedHashMap<String, FeatureCollection>();
    	var cacheKeys = new LinkedHashMap<String, String>();
    	var layerBytes = new IdentityHashMap<GeoData, byte[]>();
    	in.getInputs().entrySet()
    		.stream()
    		.filter(l -> !l.getKey().equals("time-meta"))
    		.forEach(e -> {
    			layers.put(e.getKey(), shift(e.getValue().toFeatureCollection()));
    			if(runCache != null)
    				cacheKeys.put(e.getKey(), runCache.keyFor(e.getKey(),
    					layerBytes.computeIfAbsent(e.getValue(), GeoData::toBytes)));
    		});
    	var output = new File(Ctx.INSTANCE.getOptions().targetDirectory(), filename+"."+extension).toPath();
    	new MltPmtilesCompiler().compile(layers, maxZoom, output, cacheKeys, runCache);

    	var split = PmtilesSplitter.split(output);
    	log.info("Split PMTiles archive into {} chunk(s)", split.chunks().size());
    	var genDirectory = Ctx.INSTANCE.getOptions().targetGenDirectory().toPath();
    	Files.createDirectories(genDirectory);
    	PmtilesSplitter.writeTypescriptMetadata(
    		genDirectory.resolve("pmtiles-meta-"+filename+".ts"),
    		split
    	);

        return Content.empty();
    }
    
    // Shift geometries whose longitudes all lie outside [-180, 180] back into
    // the normal range before tiling.
    private FeatureCollection shift(FeatureCollection fc) {
    	for(var f:fc.getFeatures()) {
    		if(f.getGeometry().streamPoints().allMatch(p->p.lng()>180)) {
    			f.setGeometry(translate(f.getGeometry(), ln->ln-360));
    		}
    		if(f.getGeometry().streamPoints().allMatch(p->p.lng()<-180)) {
    			f.setGeometry(translate(f.getGeometry(), ln->ln+360));
    		}
    	}
		return fc;
    }

	private <T> Geometry translate(Geometry geometry, DoubleUnaryOperator lngChanger) {
		geometry.transformPoints(p->
			new LngLat(lngChanger.applyAsDouble(p.lng()), p.lat())
		);
		return geometry;
	}

	@Override
    public List<StepExecutor> createAutoSteps() {
    	var meta = new PropsMeta();
    	meta.setFilenameSuffix(filename);
    	meta.setDescription(new StepDescription(
    		getDescription().getId()+"_meta",
    		getDescription().getGroup(),
    		getDescription().getStep()+"_meta",
    		meta
    	));
    	meta.setId(meta.getDescription().getId());
    	meta.getInputMapping().putAll(this.getInputMapping());
    	meta.getInputMapping().put("highlights", "highlights.PREPARE_EXPORT");
    	return List.of(meta);
    }
}
