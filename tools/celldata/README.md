# RF Sentinel cell tower tiles

Cell tower positions for RF Sentinel's fake-tower check, one gzipped CSV per 1° square:
`t/<lat>_<lon>.csv.gz`, lines `radio,mcc,mnc,area,cell,lat*1e4,lon*1e4,range_m`.

**Source and licence.** Cell tower data from [OpenCelliD](https://opencellid.org), licensed under
[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). This derived dataset is shared under the same
licence. Changes: split into 1° tiles, coordinates rounded to 4 decimals, columns other than the ones above dropped.
Rebuilt monthly from OpenCelliD's full export.

**No warranty.** Crowd-sourced data provided "as is", without warranty of any kind, express or implied, including
accuracy, completeness or fitness for a purpose. It may be incomplete, outdated or wrong. Not for navigation, safety
or emergency use. The maintainers accept no liability for any use of it. OpenCelliD and Unwired Labs do not endorse
this project.
