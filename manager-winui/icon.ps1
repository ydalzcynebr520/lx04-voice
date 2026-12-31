# Create an original 48px BGRA waveform icon for the executable, title bar and tray.
param([Parameter(Mandatory=$true)][string]$Path)
$stream = [IO.File]::Create($Path)
$writer = [IO.BinaryWriter]::new($stream)
try {
    $writer.Write([byte[]]@(0,0,1,0,1,0,48,48,0,0,1,0,32,0))
    $writer.Write([int](40+48*48*4+48*8))
    $writer.Write([int]22)
    foreach($value in 40,48,96,2097153,0,9216,0,0,0,0) { $writer.Write([int]$value) }
    $bars = @(6,12,17,10,5)
    for($y=0;$y -lt 48;$y++){
        for($x=0;$x -lt 48;$x++){
            $dx=[Math]::Max(0.0,[Math]::Abs($x-23.5)-12)
            $dy=[Math]::Max(0.0,[Math]::Abs($y-23.5)-12)
            $color=[byte[]]@(57,38,24,255)
            if ($dx*$dx+$dy*$dy -gt 132.25) { $color=[byte[]]@(0,0,0,0) }
            for($i=0;$i -lt 5;$i++){
                if([Math]::Abs($x-9.5-7*$i) -lt 2 -and [Math]::Abs($y-23.5) -lt $bars[$i]){
                    $color=[byte[]]@((255-$y),(153+2*$y),115,255)
                }
            }
            $writer.Write($color)
        }
    }
    $writer.Write([byte[]]::new(384))
}finally{ $writer.Dispose(); $stream.Dispose() }
