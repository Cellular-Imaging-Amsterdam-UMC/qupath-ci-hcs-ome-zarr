package qupath.ext.cihcs;

import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Optional OME-XML annotations, associated with fields by the OME series index. */
final class HcsOmeXml {
    record Channel(String name, Integer color, String excitation, String emission) {}
    record Image(String name, double x, double y, double z, double interval, double magnification,
                 List<Double> seconds, List<Channel> channels, Map<String, String> details, Element element) {}

    // Reopening a field must not parse thousands of plate images again.
    private record Index(Path root, long size, long modified, long seriesTime, Map<String,Image> images) {}
    private static volatile Index last;

    static synchronized Map<String, Image> read(Path root) {
        var dir = root.resolve("OME");
        var xml = dir.resolve("METADATA.ome.xml");
        if (!Files.isRegularFile(xml)) return Map.of();
        try {
            var idx = dir.resolve(".zattrs");
            long size=Files.size(xml), modified=Files.getLastModifiedTime(xml).toMillis();
            long seriesTime=Files.isRegularFile(idx)?Files.getLastModifiedTime(idx).toMillis():-1;
            if (size > 32L * 1024 * 1024) return Map.of();
            var cached=last;
            if(cached!=null && cached.root.equals(root) && cached.size==size && cached.modified==modified
                    && cached.seriesTime==seriesTime) return cached.images;
            var series = seriesTime < 0 ? null : HcsPlate.attributes(dir).getAsJsonArray("series");
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setExpandEntityReferences(false);
            var document = factory.newDocumentBuilder().parse(xml.toFile());
            var images = document.getElementsByTagNameNS("*", "Image");
            if (series != null && images.getLength() != series.size()) return Map.of();
            var paths = new HashMap<String,String>();
            if (series==null) {
                var plate=HcsPlate.attributes(root).getAsJsonObject("plate");
                var wells=new HashMap<String,String>();
                for(var element:plate.getAsJsonArray("wells")){
                    var well=element.getAsJsonObject();
                    wells.put(well.get("rowIndex").getAsInt()+":"+well.get("columnIndex").getAsInt(),well.get("path").getAsString());
                }
                var plates=children(document.getDocumentElement(),"Plate");
                if (plates.size()!=1) return Map.of();
                for(var well:children(plates.getFirst(),"Well")){
                    var base=wells.get(well.getAttribute("Row")+":"+well.getAttribute("Column"));
                    if(base==null)continue;
                    var samples=children(well,"WellSample");
                    var entries=HcsPlate.attributes(HcsPlate.group(root,base)).getAsJsonObject("well").getAsJsonArray("images");
                    if(entries.size()!=samples.size())continue;
                    for(int j=0;j<samples.size();j++){
                        var ref=child(samples.get(j),"ImageRef");
                        if(ref!=null)paths.put(ref.getAttribute("ID"),base+"/"+entries.get(j).getAsJsonObject().get("path").getAsString());
                    }
                }
            }
            var objectives = document.getElementsByTagNameNS("*", "Objective");
            var magnifications = new HashMap<String, Double>();
            for (int i = 0; i < objectives.getLength(); i++) {
                var objective = (Element) objectives.item(i);
                magnifications.put(objective.getAttribute("ID"), number(objective.getAttribute("NominalMagnification")));
            }
            var result = new LinkedHashMap<String, Image>();
            for (int i = 0; i < images.getLength(); i++) {
                var image = (Element) images.item(i);
                var path=series==null ? paths.get(image.getAttribute("ID")) : series.get(i).getAsString();
                if(path==null)continue;
                var pixels = child(image, "Pixels");
                if (pixels == null) continue;
                var channels = new ArrayList<Channel>();
                for (var element : children(pixels, "Channel"))
                    channels.add(new Channel(element.getAttribute("Name"), color(element.getAttribute("Color")),
                            valueWithUnit(element, "ExcitationWavelength"), valueWithUnit(element, "EmissionWavelength")));
                var details = new LinkedHashMap<String, String>();
                put(details, "OME image ID", image.getAttribute("ID"));
                put(details, "OME significant bits", pixels.getAttribute("SignificantBits"));
                var date = child(image, "AcquisitionDate");
                if (date != null) put(details, "OME acquisition date", date.getTextContent());
                var plane = child(pixels, "Plane");
                if (plane != null) for (var axis : List.of("X", "Y", "Z"))
                    put(details, "OME first plane position " + axis, valueWithUnit(plane, "Position" + axis));
                for (int c = 0; c < channels.size(); c++) {
                    var channel = channels.get(c);
                    put(details, "OME channel " + (c + 1) + " excitation", channel.excitation());
                    put(details, "OME channel " + (c + 1) + " emission", channel.emission());
                }
                var objective = child(image, "ObjectiveSettings");
                var mag = objective == null ? Double.NaN : magnifications.getOrDefault(objective.getAttribute("ID"), Double.NaN);
                result.put(path, new Image(image.getAttribute("Name"),
                        quantity(pixels, "PhysicalSizeX", "µm", false), quantity(pixels, "PhysicalSizeY", "µm", false),
                        quantity(pixels, "PhysicalSizeZ", "µm", false), quantity(pixels, "TimeIncrement", "s", true),
                        mag, planeTimes(pixels), List.copyOf(channels), Map.copyOf(details), image));
            }
            last=new Index(root,size,modified,seriesTime,Map.copyOf(result));
            return last.images;
        } catch (Exception error) {
            LoggerFactory.getLogger(HcsOmeXml.class).warn("Ignoring unreadable optional OME-XML in {}", root, error);
            return Map.of();
        }
    }

    static String acquisitionXml(Image image) throws Exception {
        var src=image.element();
        synchronized(src.getOwnerDocument()){
            var original=src.getOwnerDocument().getDocumentElement();
            var doc=DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().newDocument();
            var root=doc.createElementNS(original.getNamespaceURI(),"OME");
            doc.appendChild(root);
            var ref=child(src,"InstrumentRef");
            var instruments=children(original,"Instrument");
            for(var i:instruments)if(instruments.size()==1 || ref!=null && ref.getAttribute("ID").equals(i.getAttribute("ID")))
                root.appendChild(doc.importNode(i,true));
            var copy=(Element)doc.importNode(src,true);
            root.appendChild(copy);
            var pixels=child(copy,"Pixels");
            if(pixels!=null)for(var name:List.of("BinData","TiffData","Plane"))
                children(pixels,name).forEach(pixels::removeChild);
            var refs=new java.util.HashSet<String>();
            var links=src.getElementsByTagNameNS("*","AnnotationRef");
            for(int i=0;i<links.getLength();i++)refs.add(((Element)links.item(i)).getAttribute("ID"));
            if(!refs.isEmpty())for(var fields:children(original,"StructuredAnnotations")){
                var out=doc.createElementNS(root.getNamespaceURI(),"StructuredAnnotations");
                for(var map:children(fields,"MapAnnotation"))if(refs.contains(map.getAttribute("ID")))
                    out.appendChild(doc.importNode(map,true));
                if(out.hasChildNodes())root.appendChild(out);
            }
            var output=new java.io.StringWriter();
            javax.xml.transform.TransformerFactory.newDefaultInstance().newTransformer().transform(
                    new javax.xml.transform.dom.DOMSource(doc),new javax.xml.transform.stream.StreamResult(output));
            return output.toString();
        }
    }

    private static List<Double> planeTimes(Element pixels) {
        int frames;
        try { frames = Integer.parseInt(pixels.getAttribute("SizeT")); }
        catch (NumberFormatException ignored) { return List.of(); }
        var planes = children(pixels, "Plane");
        if (frames < 2 || planes.size() < frames) return List.of();
        var times = new double[frames];
        java.util.Arrays.fill(times, Double.POSITIVE_INFINITY);
        for (var plane : planes) {
            try {
                int t = Integer.parseInt(plane.getAttribute("TheT"));
                var unit = plane.getAttribute("DeltaTUnit");
                double seconds = Double.parseDouble(plane.getAttribute("DeltaT")) * HcsPyramid.unitFactor(unit.isEmpty() ? "s" : unit, true);
                if (t >= 0 && t < frames && Double.isFinite(seconds)) times[t] = Math.min(times[t], seconds);
            } catch (NumberFormatException ignored) {
                // Plane acquisition time is optional.
            }
        }
        for (int i = 0; i < frames; i++)
            if (!Double.isFinite(times[i]) || i > 0 && times[i] <= times[i - 1]) return List.of();
        return java.util.Arrays.stream(times).boxed().toList();
    }

    private static double quantity(Element element, String attribute, String defaultUnit, boolean time) {
        var unit = element.getAttribute(attribute + "Unit");
        if (unit.isEmpty()) unit = defaultUnit;
        return number(element.getAttribute(attribute)) * HcsPyramid.unitFactor(unit, time);
    }

    private static double number(String value) {
        try {
            var v = Double.parseDouble(value);
            return Double.isFinite(v) && v > 0 ? v : Double.NaN;
        } catch (NumberFormatException ignored) { return Double.NaN; }
    }

    private static Integer color(String value) {
        try { return (int) (Long.parseLong(value) >>> 8) & 0xFFFFFF; }
        catch (NumberFormatException ignored) { return null; }
    }

    private static String valueWithUnit(Element el, String name) {
        var value = el.getAttribute(name);
        return value.isEmpty() ? "" : (value + " " + el.getAttribute(name + "Unit")).strip();
    }

    private static void put(Map<String, String> fields, String name, String value) {
        if (!value.isBlank()) fields.put(name, value.strip());
    }

    private static Element child(Element parent, String name) {
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element && name.equals(element.getLocalName())) return element;
        return null;
    }

    private static List<Element> children(Element parent, String name) {
        var result = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element && name.equals(element.getLocalName())) result.add(element);
        return result;
    }

    private HcsOmeXml() {}
}
