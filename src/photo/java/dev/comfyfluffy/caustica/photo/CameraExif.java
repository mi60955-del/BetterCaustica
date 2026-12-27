package dev.comfyfluffy.caustica.photo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * Nikon Z 8 style EXIF and Type-3 MakerNote metadata attached to photographs written.
 *
 * <p>Two containers are supported: the PNG {@code eXIf} chunk (pure TIFF EXIF bytes spliced right after
 * IHDR, which ExifTool/Exiv2/Lightroom read natively) and TIFF/DNG RAW files, where tags live in IFD0 plus
 * the standard ExifIFD pointer (34665) and MakerNote (37500) inside that ExifIFD.
 *
 * <p>The MakerNote follows Nikon Type 3: 10-byte header {@code "Nikon\0" + 02 10 00 00}, an embedded
 * {@code II*\0} TIFF header at byte 10 of the MakerNote, and value offsets inside that IFD relative to
 * the embedded TIFF header, so the block is position-independent wherever the outer EXIF places it.
 * Only documented unencrypted Nikon tags are written.
 */
final class CameraExif {
    static final String MAKE = "NIKON CORPORATION";
    static final String MODEL = "NIKON Z 8";
    static final String SOFTWARE = "NIKON Z 8 Ver.1.00";
    static final String SERIAL = "3000123";
    static final byte[] MAKER_NOTE_VERSION = {'0','2','1','0'};

    private static final DateTimeFormatter EXIF_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss");
    private static final AtomicInteger SHUTTER_COUNT =
            new AtomicInteger((int)(System.currentTimeMillis() % 1000000L) + 1);
    private static final int TAG_EXIF_IFD = 34665;
    private static final int TAG_MAKER_NOTE = 37500;

    private final LocalDateTime time;
    private final int width, height;
    private final double seconds, fNumber, focalMm, focusMeters, maxApertureF;
    private final int iso, program, meteringMode, exposureMode, compensationThirds, shutterCount;
    private final boolean autoIso;
    private final String focusMode, lensMake, lensModel, wbString;
    private final int lensMinFocal, lensMaxFocal, lensTypeMask;
    private final double lensMinF, lensMaxF, sensorWidthMm, sensorHeightMm;

    private CameraExif(LocalDateTime time, int width, int height, double seconds, double fNumber, double focalMm,
                       double focusMeters, double maxApertureF, int iso, int program, int meteringMode,
                       int exposureMode, int compensationThirds, int shutterCount, boolean autoIso,
                       String focusMode, String lensMake, String lensModel, String wbString,
                       int lensMinFocal, int lensMaxFocal, int lensTypeMask,
                       double lensMinF, double lensMaxF, double sensorWidthMm, double sensorHeightMm) {
        this.time = time;
        this.width = width;
        this.height = height;
        this.seconds = seconds;
        this.fNumber = fNumber;
        this.focalMm = focalMm;
        this.focusMeters = focusMeters;
        this.maxApertureF = maxApertureF;
        this.iso = iso;
        this.program = program;
        this.meteringMode = meteringMode;
        this.exposureMode = exposureMode;
        this.compensationThirds = compensationThirds;
        this.shutterCount = shutterCount;
        this.autoIso = autoIso;
        this.focusMode = focusMode;
        this.lensMake = lensMake;
        this.lensModel = lensModel;
        this.wbString = wbString;
        this.lensMinFocal = lensMinFocal;
        this.lensMaxFocal = lensMaxFocal;
        this.lensTypeMask = lensTypeMask;
        this.lensMinF = lensMinF;
        this.lensMaxF = lensMaxF;
        this.sensorWidthMm = sensorWidthMm;
        this.sensorHeightMm = sensorHeightMm;
    }

    static CameraExif capture(Z8Settings settings, Z24120Optics.Exposure optics, Z8PhotoSize size,
                              double seconds, int iso, LocalDateTime time) {
        ZoomLens lens = optics != null ? optics.lens : settings.lens;
        double focal = optics != null ? optics.indicatedFocal() : settings.focalLength();
        Z8Settings.Exposure lastOpen = settings.lastExposure(false);
        double fNumber = optics != null ? optics.fNumber()
                : lastOpen != null ? lastOpen.aperture() : 4.0;
        double focus = optics != null ? optics.focusMeters() : settings.distance();
        return build(settings,lens,size.width,size.height,size.sensor(),seconds,iso,time,focal,fNumber,focus,
                lens.wideOpen(focal),settings.meter,settings.mode,settings.compensationThirds);
    }

    static CameraExif legacy(double seconds, int iso, int width, int height, LocalDateTime time) {
        return build(null,ZoomLens.Z24_120,width,height,SensorFormat.Z8_FX,seconds,iso,time,24.0,2.8,2.0,
                4.0,Z8Settings.Meter.MATRIX,Z8Settings.Mode.P,0);
    }

    private static CameraExif build(Z8Settings settings, ZoomLens lens, int width, int height,
                                    SensorFormat sensor, double seconds, int iso, LocalDateTime time,
                                    double focal, double fNumber, double focusMeters, double maxApertureF,
                                    Z8Settings.Meter meter, Z8Settings.Mode mode, int compensationThirds) {
        boolean autofocus = settings == null || settings.usesAutofocus();
        boolean autoIso = settings != null && settings.autoIso;
        String lensMake = lens == ZoomLens.XCD35_100 ? "Hasselblad" : "NIKON";
        String lensModel = lensModel(lens);
        int lensTypeMask = lens == ZoomLens.Z58_NOCT ? (0x01 | 0x04 | 0x40)
                : lens == ZoomLens.Z100_400 || lens == ZoomLens.Z600_TC ? (0x04 | 0x08 | 0x40) : (0x04 | 0x40);
        int expProgram = switch (mode) { case P -> 2; case A -> 3; case S -> 4; case M -> 1; };
        int meterMode = switch (meter) { case MATRIX -> 5; case CENTER -> 2; case SPOT -> 3; };
        return new CameraExif(time,width,height,seconds,fNumber,focal,focusMeters,maxApertureF,
                iso,expProgram,meterMode,mode == Z8Settings.Mode.M ? 1 : 0,
                compensationThirds,SHUTTER_COUNT.getAndIncrement(),autoIso,
                autofocus ? "AF-S" : "MF",lensMake,lensModel,"AUTO",
                lens.wide,lens.tele,lensTypeMask,lens.wideOpen(lens.wide),lens.wideOpen(lens.tele),
                sensor.widthMm(),sensor.heightMm());
    }

    private static String lensModel(ZoomLens lens) {
        return switch (lens) {
            case Z24_120 -> "NIKKOR Z 24-120mm f/4 S";
            case Z100_400 -> "NIKKOR Z 100-400mm f/4.5-5.6 VR S";
            case Z58_NOCT -> "NIKKOR Z 58mm f/0.95 S Noct";
            case Z600_TC -> "NIKKOR Z 600mm f/4 TC VR S";
            case Z14_24 -> "NIKKOR Z 14-24mm f/2.8 S";
            case XCD35_100 -> "XCD 35-100mm f/2.8-4";
        };
    }

    CameraExif at(LocalDateTime newTime) {
        return new CameraExif(newTime,width,height,seconds,fNumber,focalMm,focusMeters,maxApertureF,iso,
                program,meteringMode,exposureMode,compensationThirds,SHUTTER_COUNT.getAndIncrement(),autoIso,
                focusMode,lensMake,lensModel,wbString,lensMinFocal,lensMaxFocal,lensTypeMask,
                lensMinF,lensMaxF,sensorWidthMm,sensorHeightMm);
    }

    private List<Tag> ifd0Tags() {
        return List.of(
                ascii(271,MAKE), ascii(272,MODEL), shorts(274,1),
                rational(282,72,1), rational(283,72,1), shorts(296,2),
                ascii(305,SOFTWARE), ascii(306,time.format(EXIF_TIME)));
    }

    /** IFD0 tags for RawDng (caller removes pre-existing duplicates before adding these). */
    List<RawDng.Tag> dngIfd0Tags() {
        List<Tag> internal = new ArrayList<>(ifd0Tags());
        internal.add(new Tag(TAG_EXIF_IFD,4,1,new byte[4]));
        List<RawDng.Tag> out = new ArrayList<>(internal.size());
        for (Tag t : internal) {
            out.add(new RawDng.Tag(t.id(),t.type(),t.count(),t.data()));
        }
        return out;
    }

    /** ExifIFD block (entries + overflow data) placed at exifIfdPos from the TIFF base (file byte 0). */
    byte[] exifIfdBlock(int exifIfdPos, boolean forRaw) {
        return exifDir(forRaw).build(exifIfdPos,0);
    }

    /** Standalone EXIF TIFF stream for a PNG eXIf chunk. */
    byte[] tiffForPng() {
        Dir ifd0 = new Dir();
        for (Tag t : ifd0Tags()) ifd0.put(t);
        ifd0.put(new Tag(TAG_EXIF_IFD,4,1,new byte[4]));
        int exifPos = 8 + ifd0.build(8,0).length;
        ifd0.put(longTag(TAG_EXIF_IFD,exifPos));
        byte[] ifd0Block = ifd0.build(8,0);
        byte[] exifBlock = exifIfdBlock(exifPos,false);
        byte[] tiff = new byte[8+ifd0Block.length+exifBlock.length];
        ByteBuffer header = ByteBuffer.wrap(tiff).order(ByteOrder.LITTLE_ENDIAN);
        header.put((byte)'I').put((byte)'I').putShort((short)42).putInt(8);
        System.arraycopy(ifd0Block,0,tiff,8,ifd0Block.length);
        System.arraycopy(exifBlock,0,tiff,8+ifd0Block.length,exifBlock.length);
        return tiff;
    }

    private Dir exifDir(boolean forRaw) {
        Dir dir = new Dir();
        long[] sFrac = fraction(seconds,10000);
        long[] fFrac = fraction(fNumber,100);
        dir.put(rational(33434,sFrac[0],sFrac[1]));               // ExposureTime (s)
        dir.put(rational(33437,fFrac[0],fFrac[1]));               // FNumber
        dir.put(shorts(34850,program));                           // ExposureProgram
        dir.put(shorts(34855,Math.min(65535,iso)));               // ISOSpeedRatings
        dir.put(raw(36864,"0232".getBytes(StandardCharsets.US_ASCII))); // ExifVersion
        dir.put(ascii(36867,time.format(EXIF_TIME)));             // DateTimeOriginal
        dir.put(ascii(36868,time.format(EXIF_TIME)));             // DateTimeDigitized
        dir.put(ascii(36881,offsetString()));                     // OffsetTimeOriginal
        dir.put(srational(37377,Math.round(-Math.log(seconds)/Math.log(2.0)*64.0),64)); // ShutterSpeedValue (APEX)
        dir.put(rational(37378,Math.max(0,Math.round(2*Math.log(fNumber)/Math.log(2.0)*64.0)),64)); // ApertureValue
        dir.put(srational(37380,compensationThirds,3));           // ExposureBiasValue (1/3 EV)
        dir.put(rational(37381,Math.max(0,Math.round(2*Math.log(maxApertureF)/Math.log(2.0)*64.0)),64)); // MaxAperture
        dir.put(shorts(37383,meteringMode));                      // MeteringMode
        dir.put(shorts(37384,0));                                 // LightSource
        dir.put(shorts(37385,0));                                 // Flash: did not fire
        dir.put(rational(37386,Math.round(focalMm*100.0),100));   // FocalLength (mm)
        dir.put(longTag(40962,width));                            // PixelXDimension
        dir.put(longTag(40963,height));                           // PixelYDimension
        dir.put(rational(41486,Math.round(width/(sensorWidthMm/10.0)),1));  // FocalPlaneXResolution
        dir.put(rational(41487,Math.round(height/(sensorHeightMm/10.0)),1)); // FocalPlaneYResolution
        dir.put(shorts(41488,3));                                 // FocalPlaneResolutionUnit: cm
        dir.put(shorts(41985,0));                                 // CustomRendered
        dir.put(shorts(41986,exposureMode));                      // ExposureMode
        dir.put(shorts(41987,0));                                 // WhiteBalance: Auto
        dir.put(rational(41988,1,1));                             // DigitalZoomRatio
        double sensorDiag = Math.sqrt(sensorWidthMm*sensorWidthMm+sensorHeightMm*sensorHeightMm);
        int equiv = (int)Math.max(1,Math.round(focalMm*43.2666/sensorDiag));
        dir.put(shorts(41989,equiv));                             // FocalLengthIn35mmFilm
        dir.put(shorts(41990,0));                                 // SceneCaptureType
        dir.put(shorts(41992,0));                                 // Contrast
        dir.put(shorts(41993,0));                                 // Saturation
        dir.put(shorts(41994,0));                                 // Sharpness
        dir.put(shorts(41996,0));                                 // SubjectDistanceRange
        dir.put(ascii(42033,SERIAL));                             // SerialNumber (body)
        dir.put(rationals4(42034,lensMinFocal,lensMaxFocal,lensMinF,lensMaxF)); // LensInfo
        dir.put(ascii(42035,lensMake));                           // LensMake
        dir.put(ascii(42036,lensModel));                          // LensModel
        dir.put(raw(TAG_MAKER_NOTE,makeMakerNote(forRaw)));       // MakerNote (Nikon Type 3)
        return dir;
    }

    private String offsetString() {
        String text = time.atZone(ZoneId.systemDefault()).getOffset().getId();
        if ("Z".equals(text)) text = "+00:00";
        if (text.length() == 5) text = text.substring(0,3)+":"+text.substring(3);
        return text;
    }

    /** Self-contained Nikon Type 3 MakerNote block (offsets relative to embedded TIFF at byte 10). */
    private byte[] makeMakerNote(boolean forRaw) {
        Dir mn = new Dir();
        mn.put(new Tag(0x0001,7,4,MAKER_NOTE_VERSION));                 // MakerNoteVersion
        mn.put(shorts(0x0002,Math.min(65535,iso),Math.min(65535,iso)));  // ISO (2 values)
        mn.put(ascii(0x0005,wbString));                                 // WhiteBalance
        mn.put(ascii(0x0007,focusMode));                                // FocusMode
        mn.put(ascii(0x000f,autoIso ? "AUTO" : "MANUAL"));              // ISOSelection
        mn.put(ascii(0x001d,SERIAL));                                   // SerialNumber
        mn.put(shorts(0x001e,1));                                       // ColorSpace: sRGB
        mn.put(shorts(0x0034,0));                                       // ShutterMode: Mechanical
        mn.put(longTag(0x0037,shutterCount));                           // MechanicalShutterCount
        if (forRaw) {
            mn.put(shorts(0x003e,1));                                   // ImageSizeRAW: Large
        }
        mn.put(ascii(0x0080,"NORMAL"));                                 // ImageAdjustment
        mn.put(new Tag(0x0083,1,1,new byte[]{(byte)lensTypeMask}));     // LensType
        mn.put(rationals4(0x0084,lensMinFocal,lensMaxFocal,lensMinF,lensMaxF)); // Lens
        if (Double.isFinite(focusMeters) && focusMeters > 0) {
            long[] fd = fraction(focusMeters,1000);
            mn.put(rational(0x0085,fd[0],fd[1]));                       // ManualFocusDistance
        }
        mn.put(rational(0x0086,1,1));                                   // DigitalZoom
        mn.put(new Tag(0x0087,1,1,new byte[]{0}));                      // FlashMode
        mn.put(shorts(0x0089,0));                                       // ShootingMode

        final int tiffStart = 10;
        final int ifdPosInMaker = tiffStart + 8;
        byte[] ifdBytes = mn.build(ifdPosInMaker,tiffStart);
        byte[] block = new byte[ifdPosInMaker+ifdBytes.length];
        byte[] head = {'N','i','k','o','n',0,2,16,0,0,'I','I',42,0,8,0,0,0};
        System.arraycopy(head,0,block,0,head.length);
        System.arraycopy(ifdBytes,0,block,ifdPosInMaker,ifdBytes.length);
        return block;
    }

    private static Tag rationals4(int id, double v1, double v2, double v3, double v4) {
        ByteBuffer buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        for (double v : new double[]{v1,v2,v3,v4}) {
            long[] f = fraction(v,1000);
            buf.putInt((int)f[0]).putInt((int)f[1]);
        }
        return new Tag(id,5,4,buf.array());
    }

    /** Best continued-fraction convergent with denominator <= 10000, so 1/160 and f/2.8 stay exact. */
    private static long[] fraction(double value, long ignoredScale) {
        long p0 = 0, q0 = 1, p1 = 1, q1 = 0;
        double x = value;
        for (int i = 0; i < 32; i++) {
            long a = (long)Math.floor(x);
            long p2 = a*p1+p0, q2 = a*q1+q0;
            if (q2 > 10000 || q2 <= 0) break;
            p0 = p1; q0 = q1; p1 = p2; q1 = q2;
            double frac = x-a;
            if (frac < 1e-10) break;
            x = 1.0/frac;
        }
        long den = q1 == 0 ? 1 : q1, num = q1 == 0 ? Math.round(value) : p1;
        if (Math.abs(value*den-num) > 1e-6*den) {
            num = Math.round(value*10000.0);
            den = 10000;
        }
        long g = gcd(Math.abs(num),den);
        return new long[]{num/g,den/g};
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long t = a % b;
            a = b;
            b = t;
        }
        return Math.max(1,a);
    }

    private static int align4(int value) { return (value+3)&~3; }

    private record Tag(int id, int type, int count, byte[] data) {}

    private static Tag ascii(int id, String value) {
        byte[] data = (value+"\0").getBytes(StandardCharsets.US_ASCII);
        return new Tag(id,2,data.length,data);
    }

    private static Tag raw(int id, byte[] value) {
        return new Tag(id,7,value.length,value);
    }

    private static Tag shorts(int id, int... values) {
        ByteBuffer buf = ByteBuffer.allocate(2*values.length).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : values) buf.putShort((short)v);
        return new Tag(id,3,values.length,buf.array());
    }

    private static Tag longTag(int id, long value) {
        ByteBuffer buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt((int)value);
        return new Tag(id,4,1,buf.array());
    }

    private static Tag rational(int id, long num, long den) {
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt((int)num).putInt((int)den);
        return new Tag(id,5,1,buf.array());
    }

    private static Tag srational(int id, long num, long den) {
        long g = gcd(Math.abs(num),Math.abs(den));
        num /= g; den /= g;
        if (den < 0) { num = -num; den = -den; }
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt((int)num).putInt((int)den);
        return new Tag(id,10,1,buf.array());
    }

    private static final class Dir {
        private final TreeMap<Integer, Tag> tags = new TreeMap<>();
        void put(Tag tag) { tags.put(tag.id(),tag); }

        byte[] build(int ifdPosInContainer, int tiffBaseInContainer) {
            int n = tags.size();
            int ifdSize = 2+12*n+4;
            int overflowStart = align4(ifdSize);
            int extraBytes = 0;
            for (Tag tag : tags.values()) {
                if (tag.data().length > 4) extraBytes += align4(tag.data().length);
            }
            byte[] block = new byte[overflowStart+extraBytes];
            ByteBuffer buf = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN);
            buf.putShort((short)n);
            int extraCursor = overflowStart;
            for (Tag tag : tags.values()) {
                buf.putShort((short)tag.id()).putShort((short)tag.type()).putInt(tag.count());
                byte[] data = tag.data();
                if (data.length <= 4) {
                    buf.put(data);
                    for (int i = data.length; i < 4; i++) buf.put((byte)0);
                } else {
                    int offset = (ifdPosInContainer+extraCursor)-tiffBaseInContainer;
                    buf.putInt(offset);
                    System.arraycopy(data,0,block,extraCursor,data.length);
                    extraCursor += align4(data.length);
                }
            }
            buf.putInt(0);
            return block;
        }
    }

    /** Splices a PNG eXIf chunk carrying raw TIFF EXIF bytes immediately after IHDR. */
    static byte[] injectPngExif(byte[] png, byte[] tiff) {
        if (png.length < 33 || png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
            throw new IllegalArgumentException("PNG stream does not start with an IHDR chunk");
        }
        int insertAt = 33;
        byte[] out = new byte[png.length+12+tiff.length];
        System.arraycopy(png,0,out,0,insertAt);
        ByteBuffer be = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN);
        be.position(insertAt);
        be.putInt(tiff.length);
        int typeOffset = insertAt+4;
        out[typeOffset] = 'e';
        out[typeOffset+1] = 'X';
        out[typeOffset+2] = 'I';
        out[typeOffset+3] = 'f';
        System.arraycopy(tiff,0,out,typeOffset+4,tiff.length);
        CRC32 crc = new CRC32();
        crc.update(out,typeOffset,4+tiff.length);
        be.position(typeOffset+4+tiff.length);
        be.putInt((int)crc.getValue());
        System.arraycopy(png,insertAt,out,be.position(),png.length-insertAt);
        return out;
    }
}
