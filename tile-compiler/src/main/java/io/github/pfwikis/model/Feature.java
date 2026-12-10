package io.github.pfwikis.model;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;

@Setter
@Getter
@EqualsAndHashCode(callSuper = true)
public class Feature extends AnyJson {

	private Geometry geometry;
	private String type = "Feature";
    private Properties properties = new Properties();
    
    public void setProperties(Properties properties) {
    	//ensures this is never null
    	if(properties != null)
    		this.properties = properties;
	}
    
    @Override
    public String toString() {
    	if(properties.simpleLabel() != null)
    		return properties.simpleLabel();
    	else if(properties.getFid() != null)
    		return "fid:"+properties.getFid();
    	else
    		return "unnamed";
    }
}
