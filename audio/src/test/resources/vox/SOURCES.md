# VOX regression set

Twelve phrases of read speech for `VoxRegressionTest` (VOICE-ROADMAP M6b), six in Finnish and six in English, from six readers: 1.6 to 2.7 s each, cut with 100 ms either side, 28.1 s and 0.9 MB in all.

## Rules

- Source: LibriVox recordings only, whose readers' recordings "will be donated to the public domain" (https://librivox.org/pages/public-domain/), of texts whose authors died before 1956, so the text is in the public domain in Finland too: here Juhani Aho (died 1921) and Jane Austen (died 1817). The alternative is a team member's scripted reading dedicated CC0 in writing.
- Never field audio or anything with bystanders, anything the plugin captured, Common Voice, TIMIT or ITU P.501.
- Readers are chosen so the set spans low and high voices by measured fundamental frequency, never by anything inferred from a name: the median of autocorrelation F0 estimates on voiced 40 ms frames (normalised cross-correlation of the 1 kHz low-passed signal, peak 0.75 or more), over 120 s of each source from 20 s in, and over each clip.
- Phrase boundaries come from the energy envelope: 10 ms blocks after a 150 Hz high-pass, at or over the background of the source's first 100 s (its 5th percentile) plus 12 dB or their 99th percentile less 50 dB, whichever is higher, with a phrase ending at a pause of 150 ms or more. No phrase has an internal pause over 0.8 s (the longest is 120 ms), and each clip is the phrase plus or minus 100 ms.
- Onsets cover plosives (/k t b/), fricatives (/s h ð/), nasals and vowels, but no /p/ or /f/: the gate weighs broadband energy, not phonemes, and the /s/ and /h/ onsets of fi02, fi04, en04 and en06 already start with 60 to 70 ms of speech 14 to 31 dB under the active level, the weak lead-in an /f/ or an aspirated /p/ also gives. Endings cover voiceless fricatives, stops, nasals and vowels. The text is the e-text the catalogue page links, matched to the phrase by its place among the pause-bounded segments and its syllable count, with the onset and ending checked acoustically.
- Format: 16 kHz mono s16le RIFF WAV, each under 100 KB.
- Noise is never committed: the test generates it from seeds. Test resources never ship in the APK, and public-domain material needs no NOTICE entry.

## Conversion

Each source file is the catalogue's original 128 kbit/s MP3, downloaded whole, its SHA-1 matching archive.org's published one. Each clip was cut offline with ffmpeg 9.0.1:

```sh
ffmpeg -ss <offset> -t <duration> -i <source.mp3> -ac 1 -ar 16000 -sample_fmt s16 -map_metadata -1 -bitexact <clip>.wav
```

From 50 ms into each clip to its last sample but one, the samples equal those of the whole source decoded by the same command without `-ss` and `-t`.

## Sources

| Source | Text                                                 | Catalogue page                                           | Source file                                                                                      | Source SHA-256                                                   | Reader as credited | Reader's median F0 |
| ------ | ---------------------------------------------------- | -------------------------------------------------------- | ------------------------------------------------------------------------------------------------ | ---------------------------------------------------------------- | ------------------ | ------------------ |
| A      | Juhani Aho (1861–1921), _Juha_, II                   | https://librivox.org/juha-kirjoittanut-juhani-aho/       | https://www.archive.org/download/juha_1107_librivox/juha_02_aho.mp3                              | db889cf83ce8c17184184ed0d5bc522f6d5ee468d31091a7186964cf8a71615f | ahjteam            | 88 Hz              |
| B      | Juhani Aho (1861–1921), _Juha_, III                  | https://librivox.org/juha-kirjoittanut-juhani-aho/       | https://www.archive.org/download/juha_1107_librivox/juha_04_aho.mp3                              | 12c45d6f44a23d714e58848ce629e0cabaa9cfc804ebf07729d2902e18b30664 | Sami Koivisto      | 150 Hz             |
| C      | Juhani Aho (1861–1921), _Juha_, VIII                 | https://librivox.org/juha-kirjoittanut-juhani-aho/       | https://www.archive.org/download/juha_1107_librivox/juha_10_aho.mp3                              | ca04bc0709db1b73eda1510f5845220f1ea85eef278c2d631e253140536a50aa | Maire Rhode        | 177 Hz             |
| D      | Jane Austen (1775–1817), _Pride and Prejudice_, X    | https://librivox.org/pride-and-prejudice-by-jane-austen/ | https://www.archive.org/download/pride_and_prejudice_librivox/prideandprejudice_10-11_austen.mp3 | 98e84c59cfd96a4edc6bbbf66758a1badba970d71a8cc3e57942b99ad26ab8da | Gord Mackenzie     | 102 Hz             |
| E      | Jane Austen (1775–1817), _Pride and Prejudice_, XLIX | https://librivox.org/pride-and-prejudice-by-jane-austen/ | https://www.archive.org/download/pride_and_prejudice_librivox/prideandprejudice_49_austen.mp3    | a7dbe6e9d422d03b801695a8a715be4560c2ee704a43ebdfc4253d25f92458aa | Gesine             | 205 Hz             |
| F      | Jane Austen (1775–1817), _Pride and Prejudice_, IV   | https://librivox.org/pride-and-prejudice-by-jane-austen/ | https://www.archive.org/download/pride_and_prejudice_librivox/prideandprejudice_04-05_austen.mp3 | a6629c8408bf2f29540b9d4ce024931c7e3b1492ee65f019841419006fdc4b72 | Kara Shallenberg   | 215 Hz             |

The e-texts: Project Gutenberg 10863 (_Juha_) and 1342 (_Pride and Prejudice_), https://www.gutenberg.org/etext/10863 and https://www.gutenberg.org/etext/1342.

## Clips

| File     | SHA-256                                                          | Source | Offset s | Duration s | Text                                         | Onset                     | Ending                  | F0     |
| -------- | ---------------------------------------------------------------- | ------ | -------- | ---------- | -------------------------------------------- | ------------------------- | ----------------------- | ------ |
| fi01.wav | b14b079f2c1586e549daaff57cb8b542545c740909ac242db31bea23db6cb1d7 | A      | 29.11    | 2.60       | Kun Juha palasi verkkoja laskemasta,         | plosive /k/               | vowel /a/               | 97 Hz  |
| fi02.wav | 5f9d7c2e792d1a4826f4e9ae86a03d8536ef45a6da049eaf90368f8e77e34174 | A      | 43.85    | 2.50       | Se tietää, että se on mieluista minulle.     | fricative /s/             | vowel /e/               | 102 Hz |
| fi03.wav | f4a04697601ef03444186ac80106936368d2609523d0840bc0b7b0ed5b6271c7 | B      | 44.89    | 2.90       | mutta eivät isot ainakaan emännän kätköt.    | nasal /m/, after a breath | stop /t/                | 152 Hz |
| fi04.wav | 1848e9b5edce8bcde819962576338718461eab925106cbffe4db53470d1a0827 | B      | 69.14    | 2.00       | Suotta taisin tehdä kalliin lahjan,          | fricative /s/             | nasal /n/               | 160 Hz |
| fi05.wav | 161d0a96700295d7e111c45f3b06a738a684b712aa4a95db935999137b9cf7b2 | C      | 33.16    | 1.80       | mutta huomenna ehkä tulee.                   | nasal /m/                 | vowel /e/               | 163 Hz |
| fi06.wav | ea83c5b4e235ef189d211644baf35358ab68fab5b96c7abd4e81b8c169d772cd | C      | 46.73    | 2.34       | oli käyty kalassa, ongella,                  | vowel /o/                 | vowel /a/               | 176 Hz |
| en01.wav | 2eeef084274ae642a760440c3edad11bc3cea47a92385654fd97dc502d18b9f7 | D      | 49.59    | 2.79       | The loo table, however, did not appear.      | fricative /ð/             | vowel                   | 99 Hz  |
| en02.wav | af3f5b7811f7843d1ae3cfedbcc38f61ccc41b80e6da9fb93022cd561426d705 | D      | 67.81    | 2.29       | and Mrs. Hurst was observing their game.     | vowel                     | nasal /m/               | 93 Hz  |
| en03.wav | d517034c74eb2f5577db5b27bc7f750d36b00317d99c87838842449f30e73dac | E      | 29.05    | 2.26       | Two days after Mr. Bennet’s return,          | plosive /t/               | nasal /n/               | 193 Hz |
| en04.wav | 736ead4f717d6be365e82e1b5f22406f7fc9d047f1a6a10ca67f3a0e398a48c7 | E      | 95.94    | 2.12       | he is walking towards the little copse.      | fricative /h/             | voiceless fricative /s/ | 207 Hz |
| en05.wav | 3b053041f30645f7a10036ddbda7513879d60074559ed30b234e8b6a03656aff | F      | 79.19    | 2.49       | But that is one great difference between us. | plosive /b/               | voiceless fricative /s/ | 221 Hz |
| en06.wav | d5e0838782383878c1c05ccd1184c5d558bce40e14d9216a8883c972f52f0f01 | F      | 65.46    | 1.96       | His character is thereby complete.           | fricative /h/             | stop /t/                | 241 Hz |
