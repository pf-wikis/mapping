package io.github.pfwikis;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import org.apache.commons.lang3.StringUtils;
import org.jsoup.Jsoup;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

public class Helper {

    public static String buildQuery(String base, String... params) {
        StringBuilder sb = new StringBuilder(base);
        sb.append("?");
        for(int i=0;i<params.length;i+=2) {
            if(i>0) {
                sb.append("&");
            }
            sb
                .append(URLEncoder.encode(params[i], StandardCharsets.UTF_8))
                .append("=")
                .append(URLEncoder.encode(params[i+1], StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    public static String handleName(String name, String pageName) {
        if(StringUtils.isBlank(name)) name = pageName;
        name = name
        	.replace("\\s+", " ")
        	.replaceAll(" +\\(.*", "")
        	.replaceAll(" *<br */?>.*", "");
        return name;
    }

    public static <T> T read(String url, String antiProtectionSecret, JavaType type) throws IOException, URISyntaxException, InterruptedException {
    	HttpClient httpClient = HttpClient.newHttpClient();
    	HttpRequest request = HttpRequest.newBuilder()
    		.header("anti-protection", antiProtectionSecret)
    		.uri(new URI(url)).build();
    	var resp = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
    	if(resp.statusCode()>=400) {
    		throw new IllegalStateException("Status: "+resp.statusCode()+"\n"+new String(resp.body()));
    	}
        var tree = Jackson.get().readTree(resp.body());
        stripHTML(tree);
        return Jackson.get().treeToValue(tree, type);
    }

    private static void stripHTML(JsonNode n) {
        n.values().forEach(c->stripHTML(c));
        if(n instanceof ObjectNode obj) {
            n.properties().forEach(prop-> {
                if(prop.getValue().isTextual()) {
                	prop.setValue(new StringNode(stripHTML(prop.getValue().textValue())));
                }
            });
        }
    }

    private static String stripHTML(String textValue) {
        return Jsoup.parseBodyFragment(textValue).text();
    }

    private static String[] REMOVED_SELECTORS = {
		"table",
		"div",
		"script",
		"input",
		"style",
		"ul.gallery",
		".mw-editsection",
		"sup.reference",
		".reference-group",
		"ol.references",
		".error",
		".nomobile",
		".noprint",
		".noexcerpt",
		".sortkey",
		"dl",
		"figure",
		".banner"
	};
    public record ArticleText(int totalArticleLength, String excerpt) {}
	public static ArticleText downloadText(String pageName, String antiProtectionSecret) throws IOException {
		HttpClient httpClient = HttpClient.newHttpClient();
    	HttpRequest request = HttpRequest.newBuilder()
    		.header("anti-protection", antiProtectionSecret)
    		.uri(URI.create(
    				buildQuery("https://pathfinderwiki.com/w/api.php",
    						"format", "json",
    						"utf8", "1",
    						"formatversion", "2",
    						"action", "parse",
    						"disablelimitreport", "true",
    						"disableeditsection", "true",
    						"disabletoc", "true",
    						"page", pageName
    				))).build();
		try {
			var rawResp = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
			if(rawResp.statusCode()>=400)
	    		throw new IOException("Returned status "+rawResp.statusCode());
	    	var resp = Jackson.get().readTree(rawResp.body());
			var parsed = resp.at("/parse/text").asText();
			if(StringUtils.isBlank(parsed)) {
				return null;
			}
			
			var doc = Jsoup.parseBodyFragment(parsed, "https://pathfinderwiki.com");
			var output = doc.select(".mw-parser-output").first();
			doc.body().children().remove();
			output.children().forEach(doc.body()::appendChild);
			
			for(var select:REMOVED_SELECTORS) {
				doc.select(select).remove();
			}
			//make URLs absolute
			doc.getElementsByAttribute("href").forEach(e->e.attr("href", e.absUrl("href")));
			//remove red links
			doc.getElementsByTag("a").forEach(a->{
				if(a.classNames().contains("new")) {
					a.childNodes().forEach(c->a.before(c));
					a.remove();
				}
			});
			//remove titles from links
			doc.getElementsByTag("a").removeAttr("title");
			doc.getAllElements().removeAttr("class");
			
			var raw = doc.body().html();
			
			int totalArticleLength = doc.body().text().length();
			
			//cut off sections
			raw = raw.replaceAll("(?s)<h\\d.*", "");
			doc = Jsoup.parseBodyFragment(raw);
			return new ArticleText(totalArticleLength, doc.body().html());
		} catch (IOException | InterruptedException e) {
			throw new RuntimeException("Failed to request "+pageName, e);
		}
	}
}
