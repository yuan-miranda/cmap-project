export default async function handler(req, res) {
    const targetUrl = `http://143.244.173.238:5000/api/coordinates.db`;

    try {
        const response = await fetch(targetUrl, {
            method: req.method,
        });

        if (!response.ok) {
            return res.status(response.status).json({ error: 'Failed to fetch coordinates database' });
        }

        const arrayBuffer = await response.arrayBuffer();
        const buffer = Buffer.from(arrayBuffer);

        res.setHeader('Content-Type', response.headers.get('content-type') || 'application/octet-stream');
        res.setHeader('Content-Disposition', 'attachment; filename="coordinates.db"');
        return res.status(200).send(buffer);
    } catch (error) {
        return res.status(500).json({ error: 'Failed to connect to VPS' });
    }
}