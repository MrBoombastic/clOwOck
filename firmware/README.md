# CGD1+ firmware

Custom firmware for the Qingping CGD1 alarm clock, installed and updated from the app
(`app/src/main/assets/cgd1_plus.bin` is built from this folder).

Based on:
- [pvvx/ATC_MiThermometer](https://github.com/pvvx/ATC_MiThermometer) (licence in `LICENSE`), with the CGD1 port by redblue-pkt;
- the CGD1+ additions from [walnutcog/QingTools](https://github.com/walnutcog/QingTools) (`src/cgd1*`);
- Telink TLSR825x SDK (`SDK/`, see `SDK/LICENSE`) and FreeRTOS;
- sound decoders in `src/decoders`: G.722 and IMA ADPCM from CherryAVP (Apache-2.0, `LICENSE.CherryAVP`),
  SBC from BlueZ (LGPL-2.1-or-later, `LICENSE.SBC`). The AMR decoder is left out.

## Building

`./build-in-docker.sh /path/to/LinuxToolChain2020-06-26.zip` builds `out/CGD1.bin` in an offline container
(see the script for the toolchain source and checksum). Then copy it to `app/src/main/assets/cgd1_plus.bin`.
