module isles/mesh

go 1.23

require github.com/easytier/easytier/easytier-go v0.0.0

replace github.com/easytier/easytier/easytier-go => ../.tools/etsrc/EasyTier-2.7.2/easytier-go

require (
	github.com/metacubex/wazero v0.0.0-20260628025728-9ae6bdcf2a7d // indirect
	github.com/pelletier/go-toml/v2 v2.2.4
	golang.org/x/sys v0.30.0 // indirect
	google.golang.org/protobuf v1.34.2 // indirect
)
