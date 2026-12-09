
package org.autoplot.wav;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioFormat.Encoding;
import javax.sound.sampled.AudioSystem;
import org.das2.datum.Units;
import org.das2.util.monitor.NullProgressMonitor;
import org.das2.util.monitor.ProgressMonitor;
import org.autoplot.binarydatasource.BinaryDataSource;
import org.das2.qds.buffer.BufferDataSet;
import org.das2.qds.MutablePropertyDataSet;
import org.das2.qds.QDataSet;
import org.das2.qds.TagGenDataSet;
import org.autoplot.datasource.AbstractDataSource;
import org.autoplot.datasource.DataSetURI;
import org.autoplot.datasource.URISplit;

/**
 * This version of the DataSource works by wrapping BinaryDataSource. It reads in the wav header, then creates a URI for the
 * BinaryDataSource.
 *
 * @author jbf
 */
public class WavDataSource2 extends AbstractDataSource {

    public WavDataSource2(URI uri) {
        super(uri);
    }

    @Override
    public QDataSet getDataSet(ProgressMonitor mon) throws Exception {
        File wavFile = DataSetURI.getFile(this.resourceURI, mon);

        AudioFileFormat fileFormat = AudioSystem.getAudioFileFormat(wavFile);
        AudioFormat audioFormat = fileFormat.getFormat();

        // See http://www.topherlee.com/software/pcm-tut-wavformat.html which says the header is 44 bytes.
        WavDataChunk chunk = findDataChunk(wavFile);

        long lheaderLength = chunk.offset;
        int headerLength= (int)lheaderLength;
        if ( lheaderLength>Integer.MAX_VALUE ) {
            throw new IllegalArgumentException("file is too big, more than 2GB is not yet supported");
        }
        
        int frameSize = audioFormat.getFrameSize();

        long lframeCount = chunk.length / frameSize;
        int frameCount= (int)lframeCount;
        if ( lframeCount>Integer.MAX_VALUE ) {
            throw new IllegalArgumentException("frame count is too big, more than 2GB is not yet supported");
        }

        int bits = audioFormat.getSampleSizeInBits();
        int frameOffset = 0;

        if ( params.get("offset")!=null ) {
            double offsetSeconds= Double.parseDouble( params.get( "offset" ) );
            frameOffset= (int) Math.floor( offsetSeconds * audioFormat.getSampleRate() );
            frameCount-= frameOffset;
        }

        if ( params.get("length")!=null ) {
            double lengthSeconds= Double.parseDouble( params.get( "length" ) );
            int frameCountLimit= (int) Math.floor( lengthSeconds * audioFormat.getSampleRate() );
            frameCount= Math.min( frameCount, frameCountLimit );
        }

        int channel;
        if ( params.get("channel")!=null ) {
            channel= Integer.parseInt(params.get("channel"));
        } else {
            channel= 0;
        }

        int byteOffset= headerLength + frameOffset * frameSize;
        int byteLength= frameCount * frameSize;
        String byteOrder= audioFormat.isBigEndian() ? "big" : "little";
        String type=null;

        switch (bits) {
            case 32:
                type= "int";
                break;
            case 24:
                type= "int24";
                break;
            case 16:
                type= "short";
                break;
            case 8:
                type= "byte";
                break;
            default:
                throw new IllegalArgumentException("number of bits not supported: "+bits );
        }

        if ( audioFormat.getEncoding()==Encoding.PCM_UNSIGNED ) {
            type = "u" + type;
        }

        Map<String,String> lparams= new HashMap<>();
        lparams.put( "byteOffset", ""+byteOffset );
        lparams.put( "byteLength", ""+byteLength );
        lparams.put( "recLength", ""+ frameSize );
        lparams.put( "recOffset", ""+ ( channel*bits/8) );
        lparams.put( "type", type );
        lparams.put( "byteOrder", byteOrder );

        URL lurl= new URL( ""+wavFile.toURI().toURL() + "?" + URISplit.formatParams(lparams) );

        BinaryDataSource bds= new BinaryDataSource( lurl.toURI() );
        MutablePropertyDataSet result= (BufferDataSet) bds.getDataSet( new NullProgressMonitor() );

        MutablePropertyDataSet timeTags= new TagGenDataSet( frameCount, 1./audioFormat.getSampleRate(), 0., Units.seconds );
        result.putProperty( QDataSet.DEPEND_0, timeTags );

        return result;

    }

    @Override
    public Map<String,Object> getMetadata(ProgressMonitor mon) throws Exception {
        File f= getFile(resourceURI,mon);
        AudioFileFormat fileFormat = AudioSystem.getAudioFileFormat(f);
        AudioFormat audioFormat= fileFormat.getFormat();
        Map<String,Object> properties= new HashMap( audioFormat.properties() );
        properties.put( "encoding", audioFormat.getEncoding() );
        properties.put( "endianness", audioFormat.isBigEndian()? "bigEndian" : "littleEndian" );
        properties.put( "channels", audioFormat.getChannels() );
        properties.put( "frame rate", audioFormat.getFrameRate() );
        properties.put( "bits", audioFormat.getSampleSizeInBits() );
        return properties;
    }

    private static class WavDataChunk {

        final long offset;
        final long length;

        WavDataChunk(long offset, long length) {
            this.offset = offset;
            this.length = length;
        }
    }

    private static WavDataChunk findDataChunk(File file)
            throws IOException {

        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {

            int riff = in.readInt();
            if (riff != 0x52494646) { // RIFF
                throw new IOException("Not a RIFF file");
            }

            long riffSize = Integer.toUnsignedLong(
                    Integer.reverseBytes(in.readInt()));

            if (in.readInt() != 0x57415645) { // WAVE
                throw new IOException("Not a WAVE file");
            }

            long end = Math.min(in.length(), 8L + riffSize);

            while (in.getFilePointer() + 8 <= end) {

                int id = in.readInt();

                long size = Integer.toUnsignedLong(
                        Integer.reverseBytes(in.readInt()));

                long offset = in.getFilePointer();

                if (offset + size > end) {
                    throw new IOException("Truncated WAV chunk");
                }

                if (id == 0x64617461) { // data
                    return new WavDataChunk(offset, size);
                }

                // RIFF chunks are padded to even byte boundaries.
                in.seek(offset + size + (size & 1));
            }

            throw new IOException("No WAV data chunk found");
        }
    }

}
